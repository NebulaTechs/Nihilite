(ns nihilite.builder.registry
  "Generic, loader-agnostic registry of hook specs + state.

   install! / uninstall! / install-fresh! / clear! / replace-bridge! /
   install-status! are the data operations. Spec-event dispatch lives
   in nihilite.builder.registry.dispatch; per-spec counters in
   nihilite.builder.registry.stats. Keeping these split lets the data store
   stay focused on idempotent ops and concurrent multi-index
   atomicity (locking over by-id / by-target / by-method). This file
   is the single source of truth for the records (HookSpec /
   HookContext / HookEvent) and the position/action normalization."
  (:require [nihilite.crafter.descriptor :as desc]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [nihilite.builder.registry.index :as index]
            [nihilite.builder.registry.runtime :as runtime]
            [nihilite.builder.registry.stats :as stats]
            [nihilite.builder.target :as target])
  (:import [java.util.concurrent ConcurrentHashMap CopyOnWriteArrayList]
           [java.util.concurrent.atomic AtomicLong]
           [java.lang.instrument Instrumentation]))

(def ^:private builtin-actions
  "The actions the dispatch layer branches on. register-action! adds to this
   set; unregister-action! may only take back what it added."
  #{:observe :modify :cancel :subscriber})

(defonce ^:private actions-registry
  (atom builtin-actions))

(defn registered-actions
  "Contract: see `nihilite.builder.api/registered-actions`."
  []
  @actions-registry)

(defn register-action!
  [action-key]
  (when (not (keyword? action-key))
    (throw (ex-info "action key must be a keyword"
                    {:nihilite/kind :nihilite/invalid-action-key
                     :nihilite/action action-key})))
  (swap! actions-registry conj action-key)
  action-key)

(defn unregister-action!
  "Contract: see `nihilite.builder.api/unregister-action!`."
  [action-key]
  (when (contains? builtin-actions action-key)
    (throw (ex-info (str "cannot unregister built-in action " action-key)
                    {:nihilite/kind :nihilite/builtin-action
                     :nihilite/action action-key
                     :nihilite/builtin builtin-actions})))
  ;; if, not when: the docstring promises false for "not there", and `when`
  ;; would hand back nil -- another distinct shape for "absent". A caller
  ;; testing this value should not have to know which.
  (if (contains? @actions-registry action-key)
    (do (swap! actions-registry disj action-key)
        true)
    false))

;; One installed hook.
;;
;; `internal-class` and `method-descriptor` are DERIVED, not read from the
;; spec map: install! computes them from `:target-internal` and
;; `:descriptor`, which are the fields a caller actually supplies.
;; `method-descriptor` holds the same string as `:descriptor`.
(defrecord HookSpec
  [id target-internal method-name position arity bridge note
   action method-key internal-class method-descriptor tag])

(defrecord HookContext
  ;; The cancellation surface mirrors HookEvent's: :cancelled? and :cancel!
  ;; are closures over one AtomicBoolean, so the state can be read and set
  ;; after the record was built. A defrecord's fields are final, so `set!` on
  ;; :cancelled throws IllegalAccessError -- \"Update to non-static final field
  ;; HookContext.cancelled attempted from a different class\" -- and the closures
  ;; keep cancellation mutable without mutating the record.
  [hook-id self args phase return-value cancelled cancelled? cancel!])

(defrecord HookEvent
  ;; Filled by ->hook-event and read from user bridges.
  [spec-id source phase self args return-value throwable
   cancelled? cancel! thread-name timestamp-ns sequence note])

(defn method-key
  [class-internal method-name descriptor]
  (str class-internal "/" method-name "#" descriptor))

(defn ctx-return
  "Return value of a HookContext/HookEvent, or nil when absent.

   Keyword access, not `.getReturnValue`: Clojure's defrecord
   implementation emits no field accessors for defrecord, so an accessor call
   on a record compiles (the hint degrades to reflection) and then throws
   `IllegalArgumentException: No matching field found` on every call.
   `emit-defrecord` emits only the IRecord/IHashEq/IObj/ILookup/
   IPersistentMap/Map/Serializable surface plus the record body, with no
   getXxx generation."
  [x]
  (cond
    (instance? HookContext x) (:return-value x)
    (instance? HookEvent x) (:return-value x)
    :else nil))

(def ^:private legal-positions
  "The positions a spec may name, in a stable order for the error message.

   A position outside this set cannot be woven: nihilite.trainer.bucket
   partitions the specs into these buckets, so a spec in another position would
   be registered, report a woven count, and never fire -- the 'registers but
   never fires' mode docs/hook-limits.md documents."
  [:entry :return :throw :redefine])

(def ^:private legal-position-set (set legal-positions))

(defn normalize-position
  "The position keyword `p` names, or nil when it names none.

   The legal positions are :entry, :return, :throw and :redefine. A
   string is matched case-insensitively.

   nil means \"this names no position\". A default would turn a typo into a
   working hook of the WRONG kind: a :return hook written as \"retrun\" would
   become an :entry hook, fire at the wrong moment, and say nothing. A caller
   that wants a default says so explicitly -- install! uses :entry when the
   spec names no position at all, and rejects anything else it cannot read."
  [p]
  (cond
    (keyword? p) (when (contains? legal-position-set p) p)
    (string? p)  (case (.toUpperCase ^String p)
                   "ENTRY"    :entry
                   "RETURN"   :return
                   "THROW"    :throw
                   "REDEFINE" :redefine
                   nil)
    :else        nil))

(defn normalize-action
  [a]
  (cond
    (nil? a)     :observe
    (keyword? a) a
    (string? a)  (keyword (.toLowerCase ^String a))
    :else        a))

(defonce ^:private by-id
  (ConcurrentHashMap.))
(defonce ^:private by-method
  (ConcurrentHashMap.))
(defonce ^:private ^Object registry-lock
  (Object.))
(defonce ^:private ^AtomicLong sequence-counter
  (AtomicLong.))

(defn- get-by-id    ^ConcurrentHashMap [] by-id)
(defn get-by-method ^ConcurrentHashMap [] by-method)

(defn next-sequence [] (.incrementAndGet ^AtomicLong sequence-counter))

(def ^:private redefine-dispatcher-timeout-ms
  "How long install! waits for the redefine dispatcher before giving up.
   The worker installs it shortly after premain returns, so this timeout leaves
   room for that startup gap without delaying ordinary installs once the
   dispatcher is ready."
  5000)

(def ^{:doc "The IFN the :redefine advice calls to reach a :redefine bridge.
  nil until the worker installs one. This public var aliases
  nihilite.builder.registry.runtime/redefine-dispatcher-ref, so both names
  refer to the same atom. The state lives in the dependency-free runtime
  leaf; install! waits on it here and dispatch reaches it downward through
  set-redefine-dispatcher!."}
  redefine-dispatcher-ref
  runtime/redefine-dispatcher-ref)

(defn set-redefine-dispatcher!
  "Publishes the :redefine dispatch IFN. Called by
   nihilite.builder.registry.dispatch/install-redefine-dispatcher!."
  [dispatch-ifn]
  (runtime/set-redefine-dispatcher! dispatch-ifn))

(defn- redefine-dispatcher-ready?
  "Whether the :redefine advice has something to call."
  []
  (some? @redefine-dispatcher-ref))

(defn- await-redefine-dispatcher!
  "Blocks until the redefine dispatcher is installed, or throws.

   A :redefine hook REPLACES the method body, so the advice can only return
   the target's value by calling the bridge through the dispatcher. arm-agent!
   arms the transformer and then starts the worker that installs the
   dispatcher, so a :redefine install landing in that gap produces a method
   that returns the stub default until the worker catches up -- a wrong
   answer, not a missing one.

   The worker installs the dispatcher shortly after premain returns, so the gap
   between agent startup and dispatcher readiness can overlap an install.
   Waiting anyway makes dispatcher readiness a guarantee rather than a timing
   observation, and costs nothing once the dispatcher is ready.

   Bounded, then it throws: a missing dispatcher means no :redefine hook can
   work, and silently installing one that returns the stub default hides that
   failure."
  [spec-id]
  (if (redefine-dispatcher-ready?)
    true
    (let [deadline (+ (System/currentTimeMillis)
                      redefine-dispatcher-timeout-ms)]
      (loop []
        (cond
          (redefine-dispatcher-ready?) true
          (> (System/currentTimeMillis) deadline)
          (throw (ex-info
                   (str "the redefine dispatcher is not installed, so a "
                        ":redefine hook cannot dispatch to its bridge (id="
                        spec-id "). Nothing installs it unless the agent is "
                        "mounted with -javaagent: or attached to.")
                   {:nihilite/kind :nihilite/redefine-dispatcher-unavailable
                    :nihilite/id spec-id
                    :nihilite/timeout-ms redefine-dispatcher-timeout-ms}))
          :else (do (Thread/sleep 20) (recur)))))))

(defn- get-or-create-bucket ^java.util.List [^ConcurrentHashMap m k]
  (or (.get m k)
      (let [fresh (CopyOnWriteArrayList.)]
        (if (nil? (.putIfAbsent m k fresh))
          fresh
          (.get m k)))))

(defn- method-bucket ^java.util.List [mk] (get-or-create-bucket by-method mk))

(defn spec-bucket
  "The specs sharing `spec`'s target/method, restricted to specs at the
   SAME position.

   Without the position filter a dispatch for one position would walk the
   other positions' specs too, and since :redefine bridges take
   (self args method-name) while every other position's bridge takes a
   single ctx, such a call throws ArityException."
  [spec]
  (let [pos (:position spec)
        bucket (if-let [mk (:method-key spec)]
                 (some-> (.get by-method mk) seq)
                 (some-> (index/matching (:target-internal spec)) seq))]
    (when (seq bucket)
      (seq (filter #(= pos (:position %)) bucket)))))

(defn- retransform-one!
  [^Instrumentation inst ^Class c]
  (.retransformClasses inst (into-array Class [c]))
  c)

(def ^{:doc "The Instrumentation that armed the AgentBuilder, published by
  trainer's agent-registerInstrumentation -- the single choke point premain,
  agentmain and the drivers all pass through. nil in a JVM that never mounted
  the agent, which is the same situation as no Instrumentation at all. This
  public var aliases nihilite.builder.registry.runtime/instrumentation-ref, so
  both names refer to the same atom."}
  instrumentation-ref
  runtime/instrumentation-ref)

(defn register-instrumentation!
  "Publishes the live Instrumentation. Called from
   nihilite.trainer.agent/agent-registerInstrumentation, which is the only
   place an Instrumentation is ever accepted -- premain, agentmain and the
   drivers that hand one straight to install all route through it."
  [^Instrumentation inst]
  (runtime/register-instrumentation! inst))

(defn- verify-target-method!
  "Contract: see `nihilite.builder.api/install!`."
  [spec-id ^String target-internal ^String method-name ^String descriptor]
  (let [result (target/check-target-method @instrumentation-ref
                                               target-internal method-name
                                               descriptor)]
    (case (:outcome result)
      :ok nil

      :not-loaded
      (log/debug "target method not checked, class not loaded:" target-internal
                 method-name)

      :method-not-found
      (throw (ex-info
               (str "no method " method-name " on " (:class-name result)
                    " matches the spec (id=" spec-id "). The hook would"
                    " register and never fire.")
               {:nihilite/kind :nihilite/target-method-not-found
                :nihilite/id spec-id
                :nihilite/target-internal target-internal
                :nihilite/method-name method-name
                :nihilite/descriptor descriptor
                :nihilite/class-name (:class-name result)}))

      :descriptor-mismatch
      (throw (ex-info
               (str "method " method-name " on " (:class-name result)
                    " does not have the descriptor " descriptor
                    " (id=" spec-id "). It has "
                    (str/join ", " (:actual result))
                    ". The hook would register and never fire.")
               {:nihilite/kind :nihilite/target-descriptor-mismatch
                :nihilite/id spec-id
                :nihilite/target-internal target-internal
                :nihilite/method-name method-name
                :nihilite/descriptor descriptor
                :nihilite/class-name (:class-name result)
                :nihilite/actual (:actual result)}))

      nil)))

(defn retransform-loaded-matching!
  "Retransforms every already-loaded, modifiable class whose name matches
   `target-internal` (slash-separated) so the armed AgentBuilder re-visits
   it against the current registry. Returns the number of classes
   retransformed — 0 when there is no Instrumentation or no matching class
   is loaded.

   Every loader tier is reachable: the advice is reached through an
   invokedynamic call site, so the woven body names no class the target's
   classloader would have to resolve.

   Each class is retransformed in its own call because retransform is
   batch-atomic: a single illegal class fails the whole batch, so one bad
   target would silently disable every other hook. Failures are collected
   and thrown after the remaining classes have been processed — per-class
   attribution without hiding anything."
([^String target-internal]
   (retransform-loaded-matching! target-internal @instrumentation-ref))
  ([^String target-internal ^Instrumentation inst]
   (if (or (nil? inst) (nil? target-internal))
     0
     (let [^Instrumentation inst inst
           dot-name (.replace ^String target-internal "/" ".")
           candidates (->> (.getAllLoadedClasses inst)
                           (filter (fn [^Class c]
                                     (and c (.equals dot-name (.getName c)))))
                           (filter (fn [^Class c] (.isModifiableClass inst c))))]
       (loop [remaining (vec candidates)
              done 0
              failed []]
         (if (empty? remaining)
           (do
             (when (seq failed)
               (throw (ex-info (str "retransform failed for "
                                    (count failed) " class(es) matching "
                                    target-internal)
                               {:target target-internal
                                :failed failed})))
             (log/debug "retransform-loaded-matching! retransformed"
                        done "class(es) for target=" target-internal)
             done)
           (let [^Class c (first remaining)
                 result (try
                          (retransform-one! inst c)
                          (catch Throwable t
                            (log/error t "retransform failed for class"
                                       (.getName c))
                            t))]
             (recur (subvec remaining 1)
                    (if (instance? Throwable result) done (inc done))
                    (if (instance? Throwable result)
                      (conj failed [(.getName c) (str result)])
                      failed)))))))))

(defonce ^:private status-index
  (java.util.concurrent.ConcurrentHashMap.))

(defonce ^:private platform-class-loader
  (ClassLoader/getPlatformClassLoader))

(defn- target-loader
  "Which classloader the loaded target class is defined by, as a keyword:

   ```clojure
   :bootstrap  ;; JDK core (java.*), loader is nil
   :platform   ;; JDK platform modules, Clojure/ByteBuddy's own classes
   :app        ;; application classpath (-cp / -jar)
   :unloaded   ;; no matching class is currently loaded
   :unknown    ;; the class is loaded but its loader cannot be determined
   ```

   Every tier is reachable: app-loader targets are dispatched through a plain
   static call to the advice, while bootstrap and platform targets go through
   invokedynamic so the call site carries no reference the target's loader
   would have to resolve."
  [^String target-internal]
  (let [dot-name (.replace target-internal "/" ".")
        klass (try
                (Class/forName dot-name false (ClassLoader/getSystemClassLoader))
                (catch ClassNotFoundException _ nil)
                ;; A class that is present but cannot be linked -- missing
                ;; supertype, missing field type -- fails with a LinkageError.
                (catch LinkageError _ nil))]
    (cond
      (nil? klass) :unloaded
      :else (let [l (.getClassLoader ^Class klass)]
              (cond
                (nil? l) :bootstrap
                (and (some? platform-class-loader) (= platform-class-loader l)) :platform
                :else :app)))))

(defn- status-record
  ^java.util.concurrent.atomic.AtomicReference [spec-id]
  (let [id (str spec-id)
        existing (.get status-index id)]
    (if (nil? existing)
      (let [created (java.util.concurrent.atomic.AtomicReference.
                      {:spec-id       id
                       :registered?   true
                       :woven-count   0
                       :pending?      true
                       :target-loader :unknown
                       :last-error    nil})]
        (if (nil? (.putIfAbsent status-index id created))
          created
          (.get status-index id)))
      existing)))

(defn- record-status!
  "Applies `f` to a spec's status record, atomically.

   updateAndGet, not get-then-set. The status of one spec can be written
   from two threads at once -- an install and an uninstall racing, or two
   installs replacing the same id -- and a read-modify-write that loses an
   update leaves the record describing something that never happened: a
   spec that was uninstalled reporting :registered? true again."
  [spec-id f]
  (let [ref ^java.util.concurrent.atomic.AtomicReference (status-record spec-id)]
    (.updateAndGet ref (reify java.util.function.UnaryOperator
                          (apply [_ cur] (f cur))))
    nil))

(defn- mark-installed! [spec-id target-internal count]
  (record-status! spec-id
    (fn [cur]
      (assoc cur :woven-count (long count)
                  :pending?    (zero? (long count))
                  :target-loader (target-loader target-internal)
                  :registered? true
                  ;; The previous attempt's error is not this attempt's.
                  ;; Keeping it would make install-status! report a failure and a
                  ;; success at the same time: :registered? true next to the
                  ;; :last-error of an install that is long over.
                  :last-error  nil))))

(defn- mark-uninstalled! [spec-id count]
  (record-status! spec-id
    (fn [cur]
      (assoc cur :woven-count (long count)
                  :pending?    false
                  :registered? false))))

(defn bump-revision!
  "Bumps the index revision counter. Called on every mutating operation so the
   transformer's negative match-cache can detect stale entries and re-query the
   registry."
  []
  (index/bump-revision!))

(defn- mark-error! [spec-id ex-msg]
  (record-status! spec-id
    (fn [cur]
      (assoc cur :last-error ex-msg))))

(defn- counter-value
  "Reads a StatsRecord counter atom into a plain long, or nil when the record
   has no such field."
  [r k]
  (some-> ^clojure.lang.Atom (get r k) deref))

(defn install-status!
  "Contract: see `nihilite.builder.api/install-status!`."
  [id]
  (let [id (str id)
        ref (.get status-index id)
        base (if (nil? ref)
               {:spec-id id :registered? false :woven-count 0 :pending? false :last-error nil}
               (assoc (.get ^java.util.concurrent.atomic.AtomicReference ref) :spec-id id))
        rec  (stats/get-stats id)]
    (if (nil? rec)
      (assoc base :fired 0 :modified 0 :cancelled 0 :exceptions 0)
      (assoc base
             :fired      (counter-value rec :fired)
             :modified   (counter-value rec :modified)
             :cancelled  (counter-value rec :cancelled)
             :exceptions (counter-value rec :exceptions)))))

(defn- normalize-spec
  "The spec's fields, read into the shapes the registry works with.

   Reads only, and throws nothing. A spec that names something the
   registry cannot use is a spec the VALIDATOR has to report, and it has
   to report it with the kind that names the problem rather than with
   whatever exception the reading happened to raise.

   That separation is not decoration. Computing the arity with (int arity)
   and the internal class name with (.replace target \"/\" \".\") while the
   spec is still raw kills a spec whose :arity is a string on a
   ClassCastException and a spec with no :target-internal on a
   NullPointerException -- both before the check written for them can run,
   which makes those checks dead code and their kinds unreachable.

   The values that are opaque labels -- :id and :tag -- are read as
   strings, because the registry has no opinion about what an id looks
   like. The values that have a grammar -- :target-internal and
   :descriptor -- are read as strings too, and the validator is what
   checks them against that grammar.

   :arity is left raw on purpose: the validator has to be able to tell
   an absent arity from one that is present and unusable."
  [spec]
  (let [{:keys [id target-internal method-name position arity
                descriptor action tag]} spec]
    {:id (some-> id str)
     :target-internal (some-> target-internal str)
     :method-name (some-> method-name str)
     :position (if (nil? position) :entry (normalize-position position))
     :arity arity
     :descriptor (some-> descriptor str)
     :action (if (contains? spec :action) (normalize-action action) :observe)
     :tag (some-> tag str)}))

(defn- derive-arity
  "The arity a spec declares, or nil when it declares none.

   The descriptor already states the parameter count, so an omitted
   :arity is redundant rather than unknown. Falling back to it makes the
   two agree by construction, and lookup-spec-for-call's
   (or (nil? ar) (= ar pcnt)) check actually run for a caller that left
   :arity out.

   The declared arity has to be an integer by the time this runs: the
   validator checks that before anything reads the number, because
   reading a non-numeric arity as one turns a bad spec into a
   ClassCastException instead of :nihilite/bad-arity.

   long, not int: an int would truncate a Long arity past 2^31 into a
   negative number and turn a spec that cannot match into one that
   mismatches for the wrong reason."
  [arity descriptor]
  (cond
    (some? arity) (long arity)
    (and (string? descriptor) (pos? (count descriptor)))
    (desc/descriptor-param-count descriptor)
    :else nil))

(defn- validate-spec!
  "The spec's shape, checked. Throws the first problem it finds.

   Every rejection is an ex-info carrying a :nihilite/kind, so a caller
   can tell what to fix without reading the message. The kinds are
   named in nihilite.builder.api/install!.

   The checks are in dependency order: a field has to be present and
   well-formed before a rule that compares it with another field can be
   applied, and a field has to be well-formed before a rule about what
   it may be combined with can mean anything.

   Returns the arity the spec declares, which is the one value derived
   from the spec that the caller needs afterwards."
  [spec norm]
  (let [spec-id    (:id norm)
        spec-target (:target-internal norm)
        spec-method (:method-name norm)
        spec-pos    (:position norm)
        spec-desc   (:descriptor norm)
        spec-action (:action norm)
        spec-tag    (:tag norm)
        arity       (:arity norm)]
    (when (empty? spec-id)
      (throw (ex-info ":id required for HookSpec"
                      {:nihilite/kind :nihilite/missing-id
                       :nihilite/spec spec})))
    (when (empty? spec-target)
      (throw (ex-info ":target-internal required for HookSpec"
                      {:nihilite/kind :nihilite/missing-target
                       :nihilite/spec spec})))
    ;; A target that is not a well-formed internal class name can never
    ;; name a class, so a hook on it would register, report a woven
    ;; count, and never fire. The check has to be the same grammar the
    ;; descriptor uses, so a name that is wrong in one is wrong in both.
    (when-not (desc/valid-class-name? spec-target)
      (throw (ex-info (str ":target-internal must be a JVM internal class name, "
                            "like \"java/util/BitSet\" (id=" spec-id ")")
                      {:nihilite/kind :nihilite/bad-target
                       :nihilite/id spec-id
                       :nihilite/target spec-target})))
    (when (empty? spec-method)
      (throw (ex-info ":method-name required for HookSpec"
                      {:nihilite/kind :nihilite/missing-method
                       :nihilite/spec spec})))
    (when (and (some? arity) (or (not (integer? arity)) (neg? arity)))
      (throw (ex-info ":arity must be a non-negative integer or nil"
                      {:nihilite/kind :nihilite/bad-arity
                       :nihilite/spec spec})))
    (when (and (some? (:tag spec)) (empty? spec-tag))
      (throw (ex-info ":tag must be a non-empty string when present"
                      {:nihilite/kind :nihilite/bad-tag
                       :nihilite/id spec-id})))
    (when (or (nil? spec-desc) (empty? spec-desc))
      (throw (ex-info (str ":descriptor required for HookSpec id=" spec-id)
                      {:nihilite/kind :nihilite/missing-descriptor
                       :nihilite/id spec-id
                       :nihilite/target spec-target
                       :nihilite/method spec-method})))
    (when-not (desc/valid-descriptor? spec-desc)
      (throw (ex-info (str ":descriptor is not a valid JVM method descriptor (id="
                            spec-id "): " (pr-str spec-desc))
                      {:nihilite/kind :nihilite/bad-descriptor
                       :nihilite/id spec-id
                       :nihilite/descriptor spec-desc
                       :nihilite/target spec-target
                       :nihilite/method spec-method})))
    (let [declared (desc/descriptor-param-count spec-desc)
          spec-arity (derive-arity arity spec-desc)]
      (when-not (nil? declared)
        (when (and (some? spec-arity) (not= spec-arity declared))
          (throw (ex-info
                   (str ":arity " spec-arity " contradicts " (pr-str spec-desc)
                        ", which declares " declared " parameter"
                        (when (not= 1 declared) "s") " (id=" spec-id ")")
                   {:nihilite/kind :nihilite/arity-descriptor-mismatch
                    :nihilite/id spec-id
                    :nihilite/arity spec-arity
                    :nihilite/descriptor spec-desc
                    :nihilite/declared-params declared
                    :nihilite/target spec-target
                    :nihilite/method spec-method})))))
    (when (and (some? spec-action) (not (contains? (registered-actions) spec-action)))
      (throw (ex-info (str ":action must be one of " (vec (registered-actions)))
                      {:nihilite/kind :nihilite/invalid-action
                       :nihilite/id spec-id
                       :nihilite/action spec-action})))
    ;; Entry advice runs before the target has a return value, so a
    ;; :modify bridge there cannot replace anything.
    (when (and (= spec-pos :entry) (= spec-action :modify))
      (throw (ex-info (str ":action :modify requires :position :return (got "
                            spec-pos ")")
                      {:nihilite/kind :nihilite/modify-requires-return
                       :nihilite/id spec-id
                       :nihilite/action spec-action
                       :nihilite/position spec-pos})))
    (when (and (= spec-pos :redefine)
               (#{:modify :cancel} spec-action))
      (throw (ex-info (str ":action :modify|:cancel invalid on :position :redefine "
                            "(id=" spec-id ")")
                      {:nihilite/kind :nihilite/invalid-action-on-redefine
                       :nihilite/id spec-id
                       :nihilite/action spec-action
                       :nihilite/position spec-pos})))
    (when (and (= spec-action :cancel) (not= spec-pos :entry))
      (throw (ex-info (str ":action :cancel requires :position :entry "
                            "(got " spec-pos ")")
                      {:nihilite/kind :nihilite/cancel-requires-entry
                       :nihilite/id spec-id
                       :nihilite/action spec-action
                       :nihilite/position spec-pos})))
    (when (and (= spec-action :subscriber)
               (not (#{:entry :return :throw} spec-pos)))
      (throw (ex-info (str ":action :subscriber only valid at :position :entry/:return/:throw "
                            "(got " spec-pos ")")
                      {:nihilite/kind :nihilite/subscriber-requires-entry
                       :nihilite/id spec-id
                       :nihilite/action spec-action
                       :nihilite/position spec-pos})))
    (when (and (= spec-pos :throw)
               (#{:modify :cancel} spec-action))
      (throw (ex-info (str ":action :modify/:cancel invalid on :position :throw "
                            "(id=" spec-id ")")
                      {:nihilite/kind :nihilite/invalid-action-on-throw
                       :nihilite/id spec-id
                       :nihilite/action spec-action
                       :nihilite/position spec-pos})))
    ;; These position names are reserved for compatibility. They are checked
    ;; against the RAW value, because normalize-position answers nil for anything
    ;; it does not recognise -- including these -- and the general rule below would
    ;; report them as an unknown position rather than as reserved names.
    (when (#{:invoke-before :invoke-return :invoke-throw} (:position spec))
      (throw (ex-info (str ":position " (:position spec) " is reserved/removed; "
                            "use :entry/:return/:throw/:redefine")
                      {:nihilite/kind :nihilite/invalid-position
                       :nihilite/id spec-id
                       :nihilite/position (:position spec)})))
    (when-not (contains? legal-position-set spec-pos)
      (throw (ex-info
              (str ":position must be one of " (pr-str legal-positions)
                   ", or the string spelling of one of them (got "
                   (pr-str (:position spec)) ", id=" spec-id "). A spec in any other "
                   "position would be registered, report a woven count, and "
                   "never fire.")
              {:nihilite/kind :nihilite/invalid-position
               :nihilite/id spec-id
               :nihilite/position (:position spec)
               :nihilite/positions legal-positions})))
    (derive-arity arity spec-desc)))

(defn- index-and-weave!
  "Index a validated spec and weave it, atomically.

   The spec is already validated when it gets here: every key it carries
   is a value the registry works with, and the target method has been
   checked against the JVM.

   ATOMICITY. The spec goes into the by-id, target and method indexes, and the
   retransform that weaves it is the only fallible step between those writes.
   When it fails, undo! takes the new spec back out of every index and puts
   the previous one back where it was, so a spec is either fully indexed and
   woven or it was never there. Without that, the spec stays in by-id while
   mark-installed! never executes: lookup returns a live hook,
   install-status! reports :registered? false, and a retry via
   install-fresh! throws :nihilite/duplicate-spec-id for something the
   caller believes was a no-op.

   A :redefine hook replaces the method body, so from the moment the
   retransform lands the advice's only route to the bridge is the
   dispatcher. The wait happens before any index is touched, so a timeout
   leaves nothing half-registered: a spec that is in by-id but never
   woven is indistinguishable from a live hook until someone checks.

   Returns true when the id was new, false when it replaced an existing
   spec."
  [norm-spec]
  (let [spec-id (:id norm-spec)
        spec-target (:target-internal norm-spec)]
    (when (= :redefine (:position norm-spec))
      (await-redefine-dispatcher! spec-id))
    (locking registry-lock
      (let [prev (.put by-id spec-id norm-spec)
            replaced? (some? prev)
            spec-target-kw (:target-internal norm-spec)
            spec-bucket (index/bucket spec-target-kw)
            spec-method-bkt (when-let [mk (:method-key norm-spec)]
                              (method-bucket mk))
            prev-bucket (when replaced?
                          (index/live-bucket (:target-internal prev)))
            prev-method-bkt (when-let [pmk (when replaced? (:method-key prev))]
                              (.get by-method pmk))
            ;; Undo everything this install wrote, putting back what was
            ;; there before. Needed because the retransform below is the
            ;; only fallible step in this block and nothing after it can run
            ;; when it throws. Without this the spec stays in by-id, the
            ;; target bucket and the method bucket while mark-installed!
            ;; never executes, so lookup returns a live hook,
            ;; install-status! reports :registered? false, and a retry via
            ;; install-fresh! throws :nihilite/duplicate-spec-id for
            ;; something the caller believes was a no-op.
            ;;
            ;; prev and norm-spec share an id -- that is the whole point of
            ;; the replace path -- so the new spec is taken out of every
            ;; index FIRST and the old one is restored after. Doing it the
            ;; other way round would delete the spec just restored.
            undo!
            (fn []
              (.remove by-id spec-id)
              (.remove spec-bucket norm-spec)
              (when spec-method-bkt (.remove spec-method-bkt norm-spec))
              ;; forget-target! only drops the key when the bucket really
              ;; did empty out, which is what keeps it from racing a
              ;; concurrent install into a different bucket.
              (index/forget-target! spec-target-kw spec-bucket)
              (when replaced?
                (.put by-id (:id prev) prev)
                (when prev-bucket (.add prev-bucket prev))
                (when prev-method-bkt (.add prev-method-bkt prev)))
              (when-not replaced?
                (stats/remove-stats spec-id))
              (bump-revision!))]
        (when replaced?
          (when prev-bucket (.remove prev-bucket prev))
          (when prev-method-bkt (.remove prev-method-bkt prev)))
        (.add spec-bucket norm-spec)
        (when spec-method-bkt (.add spec-method-bkt norm-spec))
        (when-not replaced?
          (stats/ensure-stats spec-id))
        ;; The revision bumps AFTER the index writes, not before. The
        ;; transformer's negative cache reads the revision first and the
        ;; index second, without this lock -- it runs on class-loading
        ;; threads, which must not block on registry mutations. Bumped
        ;; first, a reader could see the new revision with the index not
        ;; yet written, cache a false negative under the new revision, and
        ;; poison even the retransform this install runs below: the hook
        ;; would register, report a woven count of 0, and never fire.
        ;; Bumped last, a reader that sees the new revision necessarily
        ;; sees the completed index; a reader on the old revision may see
        ;; the new index, which is safe because only negative results are
        ;; cached.
        (bump-revision!)
        ;; A replaced spec changes the registry contents, so the armed
        ;; AgentBuilder must re-visit already-loaded matching classes —
        ;; otherwise the new bridge/position never reaches the JVM.
        (let [woven (int (try
                           (retransform-loaded-matching! spec-target)
                           (catch Throwable t
                             (undo!)
                             ;; On a replace, prev is back in place, so the
                             ;; status that already described it is still
                             ;; accurate and only needs the error recorded.
                             ;; On a first install there is nothing left to
                             ;; describe, so the status has to be told the
                             ;; spec is not registered -- the same repair
                             ;; uninstall! makes on its failure path.
                             (when-not replaced?
                               (mark-uninstalled! spec-id 0))
                             (mark-error! spec-id (.getMessage t))
                             (throw t))))]
          (if replaced?
            (do (log/info "hook replaced:" spec-id
                          "target=" spec-target
                          "method=" (:method-name norm-spec))
                (mark-installed! spec-id spec-target woven)
                false)
            (do (log/info "hook registered:" spec-id
                          "target=" spec-target
                          "method=" (:method-name norm-spec)
                          "@" (:position norm-spec)
                          "action=" (:action norm-spec)
                          (when-let [t (:tag norm-spec)] (str " tag=" t))
                          (when-let [n (:note norm-spec)] (str "// " n)))
                (mark-installed! spec-id spec-target woven)
                true)))))))

(defn install!
  "Install a hook spec under `:id`.

   The phases run in this order, because each one depends on the last:
   read the spec into the shapes the registry works in, refuse a spec
   that does not fit those shapes, and only then derive and index it.

   The derived values -- the arity, the method key, the internal class
   name -- are computed AFTER the validation, because deriving them from
   an unvalidated spec turns a bad spec into a NullPointerException
   instead of a kind a caller can branch on.

   Returns true when the id was newly registered, false when it replaced
   an existing spec."
  [spec]
  (let [norm (normalize-spec spec)
        spec-arity (validate-spec! spec norm)
        spec-id    (:id norm)
        spec-target (:target-internal norm)
        spec-method (:method-name norm)
        spec-desc   (:descriptor norm)
        norm-spec (assoc spec
                         :id spec-id
                         :target-internal spec-target
                         :method-name spec-method
                         :position (:position norm)
                         :arity spec-arity
                         :action (:action norm)
                         :tag (:tag norm)
                         :method-key (method-key spec-target spec-method spec-desc)
                         :internal-class (.replace ^String spec-target "/" ".")
                         :method-descriptor spec-desc)]
    (verify-target-method! spec-id spec-target spec-method spec-desc)
    (index-and-weave! norm-spec)))

(def ^{:doc "The Trainer's uninstall-with-retransform entry point, published
  when nihilite.trainer.installer loads. Stays nil in a JVM that never loaded
  the installer, which is the same situation as no Instrumentation: nothing to
  retransform, so the count is 0 and the zero branch below says so. This
  public var aliases nihilite.builder.registry.runtime/uninstaller-ref, so both
  names refer to the same atom."}
  uninstaller-ref
  runtime/uninstaller-ref)

(defn register-uninstaller!
  "Publishes the Trainer-side uninstall entry point. Called at load time from
   nihilite.trainer.installer through the dependency-free runtime leaf, so the
   registry does not have to load the installer."
  [uninstaller]
  (runtime/register-uninstaller! uninstaller))

(defn uninstall!
  [id]
  (let [by-id     (get-by-id)
        by-method (get-by-method)]
    (locking registry-lock
       (when-let [removed (.remove by-id (str id))]
         (let [target (:target-internal removed)
               b (index/live-bucket target)]
           (when b (.remove b removed))
           (index/forget-target! target b)
            (when-let [mk (:method-key removed)]
              (let [mb (.get by-method mk)]
                (when mb (.remove mb removed))
                (when (and mb (.isEmpty mb))
                  (.remove by-method mk mb))))
            ;; Same order as index-and-weave!: the revision bumps after the
            ;; index writes, so a stale negative-cache entry cannot survive
            ;; under the revision that outlives the mutation.
            (bump-revision!)
             (stats/remove-stats (:id removed))
            (let [uninstaller @uninstaller-ref
                  count (try
                          (if uninstaller
                            (uninstaller (str id) target)
                            0)
                          (catch Throwable t
                            ;; The spec is already out of by-id by the time the
                            ;; retransform runs, and it has to be: hook-type-matches?
                            ;; in trainer/transformer.clj reads this registry as its
                            ;; input and returns false only for a target whose
                            ;; bucket is empty, so leaving the spec in place would
                            ;; re-weave it and uninstall would do nothing. Removal
                            ;; before the retransform is therefore structural here,
                            ;; NOT an ordering mistake -- do not "fix" this by
                            ;; moving the uninstaller call earlier.
                            ;;
                            ;; What that ordering must not cost is a status that
                            ;; contradicts the registry. mark-uninstalled! below is
                            ;; the ONLY writer of :registered?. Without that write,
                            ;; a failed uninstall leaves :registered? true -- with a
                            ;; stale :woven-count and the runtime counters already reset
                            ;; to 0 by stats/remove-stats above -- for a spec that
                            ;; lookup does not return, permanently.
                            ;;
                            ;; Writing it here makes both outcomes self-consistent:
                            ;; the spec is gone, the status says so, and the error is
                            ;; still thrown rather than swallowed.
                            (mark-uninstalled! (:id removed) 0)
                            (mark-error! (:id removed) (.getMessage t))
                            (throw (ex-info (str "uninstall retransform failed for id=" id)
                                            {:nihilite/kind :nihilite/uninstall-failed
                                             :nihilite/id   id
                                             :nihilite/cause (.getMessage t)}
                                            t))))]
              ;; The status record is dropped on a successful uninstall
              ;; rather than marked: install-status! answers the same
              ;; registered? false / zero counters from its no-record
              ;; branch, and keeping one record per id ever installed
              ;; would grow without bound on an agent that churns hooks
              ;; for months. A FAILED uninstall keeps its record -- the
              ;; catch above wrote :last-error onto it, and that is the
              ;; one outcome the no-record branch cannot express.
              (.remove status-index (str (:id removed)))
              (if (zero? count)
               (log/warn "hook removed from registry but 0 classes retransformed"
                         "(agent not armed or class not loaded):" (:id removed))
               (log/info "hook removed:" (:id removed) "retransformed=" count "class(es)"))
             true))))))

(defn install-fresh!
  [spec]
  (let [{:keys [id] :as m} spec
        spec-id (str id)]
    ;; The check shares the registry lock with install!'s own mutation. Two
    ;; concurrent install-fresh! calls with the same id would otherwise both
    ;; pass this check and the second would silently REPLACE the first --
    ;; the duplicate-spec-id contract would hold only when nobody races.
    ;; locking is reentrant, so install!'s own acquisition inside is this
    ;; same thread re-entering the monitor it already holds.
    (locking registry-lock
      (when (.get by-id spec-id)
        (throw (ex-info (str ":id " spec-id " already installed; "
                              "use install! (replace) or uninstall! first")
                        {:nihilite/kind :nihilite/duplicate-spec-id
                         :nihilite/id   spec-id
                         :nihilite/spec spec})))
      (install! m))))

(defn clear!
  []
  (locking registry-lock
    (.clear by-id)
    (index/clear!)
    (.clear by-method)
    (bump-revision!)
    (stats/clear!)))

(defn matching
  "Specs currently registered for `target-internal`. The query the weaving
   machinery uses; prefer nihilite.builder.registry.index/matching when you only need
   to read, since that layer exists precisely to keep callers off the
   registry's internals."
  ^java.util.List [target-internal]
  (index/matching target-internal))

(defn list-ids
  []
  (sort (vec (.keySet by-id))))

(defn lookup
  [id]
  (.get by-id (str id)))

(defn replace-bridge!
  "Swaps a registered spec's bridge for `new-bridge`, in place.

   Contract: see `nihilite.builder.api/swap-bridge!`.

   The spec value itself is immutable, so a new map is built and every place
   that holds the old one has to be rewritten. Every one of those places
   matters:

   - `by-id` is what a fire-time lookup reads for the spec itself.
   - `index/by-target` and `by-method` are what `spec-bucket` walks, and the
     walk reads `:bridge` off the spec it finds there. A dispatch therefore
     looks the spec up in one map and calls the bridge out of another, so
     rewriting only `by-id` would swap the map the caller can see while every
     real invocation keeps running the previous bridge.

   It runs under the same lock and in the same remove-then-add shape as the
   replace branch of `install!` (see above), which is what keeps one spec
   value per id in every map.

   Deliberately does NOT bump the revision or retransform: the shape a
   transform matches on is unchanged, so the already-woven call sites are
   still correct."
  [id new-bridge]
  (let [by-id ^ConcurrentHashMap by-id
        k (str id)]
    (locking registry-lock
      (let [cur (.get by-id k)]
        (if (nil? cur)
          false
          (let [updated (assoc cur :bridge new-bridge)]
            (when-let [tb (index/live-bucket (:target-internal cur))]
              (.remove tb cur))
            (when-let [pmk (:method-key cur)]
              (when-let [pmb (.get by-method pmk)]
                (.remove pmb cur)))
            (.put by-id k updated)
            (.add (index/bucket (:target-internal updated)) updated)
            (when-let [mk (:method-key updated)]
              (.add (method-bucket mk) updated))
            (log/info "hook bridge swapped:" k)
            true))))))
