(ns nihilite.builder.eval.session
  "One eval session: its namespace, its output log, its last value, its last
   error, and the thread currently running in it.

   A session is the unit of evaluation, not a single call, because a REPL needs
   somewhere to keep a namespace and a last value between forms.

   These invariants hold this open for true streaming later, without having to
   change how evaluation works:

   1. Output goes through one function, `emit!`. When streaming arrives it
      becomes another sink inside `emit!`, and nothing else moves.
   2. Every chunk lands in ONE ordered log tagged with :stream, so the
      interleaving of out and err is recorded rather than reconstructed.
      Separate buffers would lose the order permanently.
   3. Each chunk carries a monotonic :seq, so a read can take a cursor and a
      consumer can read incrementally. The counter behind :seq counts output
      events and nothing else -- eval ids come off their own counter -- so the
      sequence stays dense and a cursor is a real index, not a set of holes.
   4. A session keeps the Thread running its eval. That reference is the only
      reason an interrupt can exist, and it cannot be recovered once dropped,
      so it is kept from the start.
   5. The log is bounded. A chatty eval must not exhaust the host JVM's heap:
      one chunk is truncated at chunk-max-chars, and the log keeps only the
      newest log-max-chunks chunks. Dropping the oldest is compatible with
      the cursor read -- read-state filters by :seq, so a caller reading from
      an older cursor simply gets fewer chunks, and the cursor stays
      monotonic without a special case.

   The output invariants live here rather than in the API namespace. The API's
   own rationale is in nihilite.builder.eval.

   The read side is here too: snapshot, stream-text and await-settled. They
   answer what a session holds, what was written to one of its streams, and
   whether it has finished. Keeping them here lets the eval protocol and
   nihilite.builder.boot share one polling loop instead of maintaining separate
   ones."
  (:import [java.io Writer]
           [java.util.concurrent LinkedBlockingQueue]
           [java.util.concurrent.atomic AtomicLong]))

(defrecord Session [id ns-obj eval-ids counter events value error
                    running queue thread closed?])

(defonce ^:private sessions (atom {}))

(def ^:private id-counter (AtomicLong. 0))

(defn- render
  "Prints v to a string without ever throwing, and derefs a var first: a REPL
   shows the value `(def a 10)` produced, not #'user/a. The value came from
   user code, so a broken printmethod must not take the session down."
  ^String [v]
  (try
    (binding [*print-length* 512
              *print-level* 8]
      (pr-str (if (var? v) (deref v) v)))
    (catch Throwable _ "<unprintable>")))

(def ^:private chunk-max-chars
  "One output chunk is truncated to this many characters. A single println of
   a huge string is one chunk, so a per-chunk bound is what keeps one write
   from growing the log without limit; the marker says so rather than
   silently dropping the tail."
  16384)

(def ^:private log-max-chunks
  "The ordered log keeps at most this many chunks. Older chunks drop first:
   read-state filters by :seq, so a caller reading from an older cursor gets
   fewer chunks, and the cursor arithmetic -- the max of what was passed in
   and the last chunk seen -- stays monotonic without any special case."
  512)

(def ^:private log-trim-threshold
  "The log is rebuilt down to log-max-chunks only when it grows past this.
   Trimming on every emit would copy the vector each time; trimming every
   log-max-chunks emissions amortises the copy to O(1) per chunk. The
   rebuild uses into [] rather than subvec alone because a subvec keeps the
   whole backing array alive -- the trim would bound the count but not the
   memory."
  1024)

(defn- truncate-chunk ^String [^String text]
  (if (<= (count text) chunk-max-chars)
    text
    (str (subs text 0 chunk-max-chars) "\n...[truncated]")))

(defn- emit!
  "The single output choke point for a session. Every chunk from every eval
   goes through here, which is what keeps the log ordered and leaves one place
   to attach a streaming sink to.

   This is also where the log's bound lives: the chunk is truncated to
   chunk-max-chars and the log is trimmed to its newest log-max-chunks
   entries once it passes log-trim-threshold. An eval that prints forever
   therefore costs a bounded amount of the host JVM's heap, not all of it."
  [^Session s stream ^String text]
  (when (and text (seq text))
    (let [n (.incrementAndGet ^AtomicLong (:counter s))]
      (swap! (:events s)
             (fn [v]
               (let [v (conj v {:seq n :stream stream :text (truncate-chunk text)})]
                 (if (> (count v) log-trim-threshold)
                   (into [] (subvec v (- (count v) log-max-chunks)))
                   v)))))))

(defn- part->string
  "Renders the (char[] or String, offset, length) forms of Writer/write."
  [x off len]
  (let [off (int off)
        len (int len)]
    (cond
      (nil? x) nil
      (string? x) (let [^String s x
                        n (min (count s) (+ off len))]
                    (when (pos? n) (subs s off (+ off n))))
      (instance? (Class/forName "[C") x)
      (let [^chars a x
            n (min (alength a) (+ off len))]
        (when (pos? n) (String. a off n)))
      :else (let [s (str x)
                  n (min (count s) (+ off len))]
              (when (pos? n) (subs s off (+ off n)))))))

(defn- session-writer ^Writer [^Session s stream]
  (proxy [Writer] []
    (write
      ([x]
       (emit! s stream
              (cond
                (nil? x) nil
                (string? x) x
                ;; A direct .write(char[]) lands here whole. part->string
                ;; handles the (chars, off, len) arity below; without this
                ;; branch the array fell through to (str x) and the log
                ;; recorded "[C@1af2d8a" instead of its contents.
                (instance? (Class/forName "[C") x) (String. ^chars x)
                ;; proxy collapses write(int) and write(Object) into this one
                ;; arity, so Writer's own write(int) -- which would encode the
                ;; code point as a character -- never runs. A boxed Integer here
                ;; is a code point: println writes the space between arguments
                ;; as write(int 32), and (str x) turned that into "32".
                ;; Measured: (println "a" 1) emitted "a321".
                (instance? Integer x) (String. (Character/toChars (int x)))
                (bytes? x) (String. ^bytes x "UTF-8")
                :else (str x))))
      ([x off len] (emit! s stream (part->string x off len))))
    (flush [] nil)
    (close [] nil)))

(defn- session-ns
  "A fresh namespace with clojure.core referred into it.

   create-ns on its own gives an empty namespace where even `+` is
   unresolvable, which is not a REPL, it is a sandpit."
  ^clojure.lang.Namespace [sid]
  (let [n (create-ns (symbol (str "nihilite.builder.eval.session." sid)))]
    (binding [*ns* n]
      (clojure.core/refer-clojure))
    n))

(defn- run-eval!
  "The body of one eval, run on the session's own thread.

   Does not touch :running -- that is the session thread's state, not this
   eval's. An eval that throws is reported to the session and the loop moves on
   to the next one, which is the whole point of having a queue."
  [^Session s ^String code]
  ;; Clear the previous failure before running, not after. A session
  ;; outlives one eval by design -- that is what makes it a REPL rather
  ;; than a function call -- so an eval that succeeds after one that threw
  ;; would otherwise keep reporting the old throwable, and a caller
  ;; polling :error could not tell "this failed" from "this failed last
  ;; time". Measured: (/ 1 0) then (* 6 7) reported the divide by zero
  ;; alongside a correct :value of 42.
  (reset! (:error s) nil)
  (try
    (binding [*ns*  (:ns-obj s)
              *out* (session-writer s :out)
              *err* (session-writer s :err)
              *e    (Exception.)]
      (doseq [f (read-string (str "[" code "]"))]
        (let [v (eval f)]
          (when (some? v)
            (reset! (:value s) (render v))
            (emit! s :out (str (render v) "\n"))))))
    (catch InterruptedException _
      ;; The eval was interrupted, not broken. Reporting it as a user error
      ;; would put an InterruptedException in :error, and a caller polling
      ;; for the reason would read "the code failed" where the truth is
      ;; "somebody asked it to stop". The interrupt flag stays set, so the
      ;; next blocking call in this thread throws again and the loop's own
      ;; .take ends it.
      (reset! (:running s) nil))
    (catch Throwable t
      (emit! s :err (str (type t) ": " (.getMessage ^Throwable t) "\n"))
      (reset! (:error s) (render t)))))

(defn- session-loop
  "Drains the session's queue on one thread, forever.

   One thread per session rather than one per eval, which is what nREPL does
   and what the semantics need: a session's namespace belongs to the session, so
   two evals running at once in it would race on the same *ns* and on the same
   binding vector. Serialising also means :running? means 'this session has work
   left' rather than 'the most recent eval has a thread', which is a question a
   caller can actually act on.

   InterruptedException does NOT end the thread. It is how both an interrupt
   and a close reach the loop, and the two mean different things: an interrupt
   asks the running eval to stop but leaves the session usable, while a close
   ends it. The session's :closed? flag says which one it was.

   Letting the exception escape kills the thread on an ordinary interrupt, so
   a session cannot serve another eval -- violating the promise in
   docs/eval-protocol.md that the thread survives and serves the next eval. The
   JVM's default handler for an uncaught exception also writes `Exception in
   thread \"...\" ` to stderr WITHOUT a trailing newline before the stack trace,
   so any other output written in that window is concatenated onto the same
   line. In a JVM whose stdout and stderr share a pipe that is one line, not
   two, and a driver matching markers per line cannot see a marker printed in
   that window. The init-done marker then arrives as `Exception in thread
   \"nihilite-eval-s1\" nihilite:init-done`.

   Nothing else ends the thread: an eval that ignores interrupts keeps
   running, and the loop stays behind it. That is honest -- a tight
   (loop [] (recur)) cannot be stopped from outside, because recur never
   checks the flag and Thread.stop was removed in JDK 20."
  [^Session s]
  (let [^LinkedBlockingQueue q (:queue s)]
    (loop []
      ;; The close is checked at the top of every turn, not only where the
      ;; interrupt is caught. A close that lands while an eval is RUNNING
      ;; interrupts that eval, and run-eval! swallows the
      ;; InterruptedException -- which clears the thread's interrupt flag --
      ;; so the following .take would block forever and the thread would
      ;; outlive the session it belongs to. Checking here means the thread
      ;; ends on the turn after the interrupted eval, whatever happened to
      ;; the flag.
      (if @(:closed? s)
        nil
        (let [task (try
                     (.take q)
                     (catch InterruptedException _
                       ;; Interrupted: either the session was closed, or an
                       ;; interrupt asked the running eval to stop. The flag
                       ;; tells them apart. In the interrupt case the session
                       ;; stays open and the loop goes back to waiting.
                       (when @(:closed? s)
                         nil)
                       (do
                         ;; Recompute rather than clear: the interrupt dropped
                         ;; whatever was queued, but a new eval may have been
                         ;; submitted since, and clearing would hide it. This
                         ;; is the same rule the post-eval path uses.
                         (reset! (:running s) (some-> (.peek q) :eid))
                         ::continue)))]
          (if (= ::continue task)
            (recur)
            (when task
              (run-eval! s (:code task))
              ;; Mark the next queued eval as the running one, rather than
              ;; clearing :running and letting start-eval! set it. Clearing
              ;; hides a second eval submitted while the first is executing:
              ;; this thread finishes the first, nils the atom, and the second
              ;; -- already taken off the queue, so queue.size is 0 too -- is
              ;; invisible to running?. A caller waiting on the queued eval is
              ;; then told the work is done while it is still running.
              (let [next (.peek q)]
                (reset! (:running s) (some-> next :eid)))
              (recur))))))))

(defn register!
  "Creates a session, starts its thread, stores it, and returns its id."
  ^String []
  (let [sid (str "s" (.incrementAndGet id-counter))
        q   (LinkedBlockingQueue.)
        s   (->Session sid
                       (session-ns sid)
                       (AtomicLong. 0)
                       (AtomicLong. 0)
                       (atom [])
                       (atom nil)
                       (atom nil)
                       ;; the eval id currently executing, or nil
                       (atom nil)
                       q
                       nil
                       ;; set when the session is closed for good; the loop
                       ;; uses it to tell a close from an interrupt
                       (atom false))
        ;; The thread closes over `s`, which does not yet carry the thread.
        ;; It never needs it: the loop only reads the queue and the atoms.
        t   (doto (Thread. ^Runnable #(session-loop s)
                        (str "nihilite-eval-" sid))
              (.setDaemon true))]
    (swap! sessions assoc sid (assoc s :thread t))
    (.start t)
    sid))

(defn lookup
  "The Session behind an id, or nil. Callers that own the id arithmetic --
   interrupt, close-session -- use this."
  ^Session [^String sid]
  (get @sessions sid))

(defn registered? [sid]
  (contains? @sessions sid))

(defn all-ids [] (vec (keys @sessions)))

(defn drop! [sid]
  (swap! sessions dissoc sid)
  nil)

(defn start-eval!
  "Queues code for evaluation on the session's thread and returns the eval id.

   Asynchronous on purpose: see nihilite.builder.eval/eval-in for why the caller must
   not be made to wait. Enqueued rather than run on a thread of its own, so
   that two evals in one session cannot race on its namespace -- and so that
   interrupt has a thread to reach even when several evals are queued."
  ^String [^Session s ^String code]
  (let [eid (.incrementAndGet ^AtomicLong (:eval-ids s))]
    ;; :running is set at enqueue time, not when the thread picks the task up.
    ;; Marking it on take would leave a window where the queue is empty and
    ;; nothing is marked -- the eval is running but :running? says otherwise,
    ;; and a caller polling for completion reads the session too early.
    (reset! (:running s) eid)
    (.put ^LinkedBlockingQueue (:queue s) {:eid eid :code code})
    (str (:id s) "/" eid)))

(defn running?
  "Whether the session has an eval executing or one still queued."
  [^Session s]
  (boolean (or @(:running s)
               (pos? (.size ^LinkedBlockingQueue (:queue s))))))

(defn stop-running!
  "Interrupts the current eval and discards anything queued behind it.

   The thread itself survives: it goes back to .take and serves the next eval.
   Use stop! to end the session.

   The interrupt reaches the thread as an InterruptedException out of .take.
   The session's :closed? flag is deliberately left alone, so the loop knows
   this is an interrupt rather than a close and keeps the session usable."
  [^Session s]
  (when-let [^Thread t (:thread s)]
    (.interrupt t))
  (when-let [^LinkedBlockingQueue q (:queue s)]
    (.clear q))
  nil)

(defn read-state
  "Reads the session's accumulated output and state.

   `since` is a cursor: pass the highest :seq you already have and only newer
   chunks come back. Pass nil for everything, which is what a caller that has
   not been polling wants.

   `:cursor` comes back monotonic -- the higher of what you passed in and the
   last chunk in this page. Deriving it from the page alone would reset it to 0
   whenever a read returned nothing new, and the caller's next read would start
   from the beginning and reprint the whole session.

   THE RUNNING FLAG IS READ BEFORE THE LOG, and that order is load-bearing.
   The session thread emits a chunk and only THEN clears :running, so a reader
   that takes the flag first and the log second cannot see the flag as
   not-running together with a log that is missing the output: if the flag
   reads as not-running, the eval had already finished and its output was
   already in the log.

   The other order loses output. A reader takes an empty log, the eval
   finishes and clears the flag, and the reader then reads the flag as
   not-running -- a finished eval that produced nothing, which is exactly what
   the caller is told. The caller stops polling and never sees the output it
   was waiting for. Measured: with the log read first, a poll that landed in
   that window reported :running? false with an empty :events, and the
   session's cursor test failed.

   The other side of that trade is that a snapshot can report an eval as
   still running when it finished a moment ago. That costs one more poll.
   Losing the output costs everything."
  [^Session s since]
  (let [running? (running? s)
        all      @(:events s)
        lower    (long (or since 0))
        events   (if (zero? lower)
                   all
                   (filterv #(> (:seq %) lower) all))]
    {:session (:id s)
     :ns (str (ns-name (:ns-obj s)))
     :events events
     :cursor (long (max lower (:seq (peek events) 0)))
     :value @(:value s)
     :error @(:error s)
     :running? running?}))

(defn unknown-state
  "The state map for a session id nobody knows.

   Same shape as read-state, so a caller reading a dead session's snapshot
   gets :running? false rather than an exception -- a session that was closed
   or never existed is not running, and a poll must be able to stop on it."
  [sid]
  {:session sid :error "unknown session" :running? false})

(defn state
  "Reads the state of a session by id. Returns the unknown-session map when
   the id belongs to no session.

   This is the one place that knows what reading an unknown session means, so
   the snapshot API and the polling loop below cannot drift apart on it."
  [sid since]
  (if-let [s (lookup sid)]
    (read-state s since)
    (unknown-state sid)))

(defn stream-text
  "Concatenates the text of every chunk written to one stream of a snapshot.

   The session keeps out and err in ONE ordered log, so this filters that log
   rather than reading two buffers; the interleaving is recorded upstream and
   this only recovers one side of it."
  [snapshot stream]
  (apply str (keep (fn [e] (when (= stream (:stream e)) (:text e)))
                   (:events snapshot))))

(def ^:private poll-interval-ms
  "How long a poll waits between reads of a session's state.

   The eval protocol and init script share this interval so their polling
   loops cannot drift."
  10)

(defn await-settled
  "Waits up to timeout-ms for a session to stop running. Returns the snapshot
   either way; :running? says which happened.

   The wait is bounded by the deadline rather than by the poll count, so a
   session that never settles costs exactly the timeout and no more."
  [sid timeout-ms]
  (let [deadline (+ (System/nanoTime)
                    (.toNanos java.util.concurrent.TimeUnit/MILLISECONDS
                              (long timeout-ms)))]
    (loop []
      (let [s (state sid nil)]
        (cond
          (not (:running? s)) s
          (> (System/nanoTime) deadline) s
          :else (do (Thread/sleep poll-interval-ms) (recur)))))))

(defn stop!
  "Closes the session: interrupts its thread, drops any queued work, and
   ends the thread. Anything already executing keeps running to completion,
   which is the cooperative limit, not a bug.

   The :closed? flag is set BEFORE the interrupt, so the loop can tell a
   close from an interrupt when the InterruptedException arrives: a close
   ends the thread, an interrupt leaves it serving the next eval."
  [^Session s]
  (reset! (:closed? s) true)
  (when-let [^Thread t (:thread s)]
    (.interrupt t))
  (when-let [^LinkedBlockingQueue q (:queue s)]
    (.clear q))
  nil)
