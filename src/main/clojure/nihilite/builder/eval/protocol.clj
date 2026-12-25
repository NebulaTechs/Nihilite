(ns nihilite.builder.eval.protocol
  "The wire format an attaching process uses to evaluate code in this JVM.

   VirtualMachine.loadAgent takes a single String and returns void, so that
   String is the only way in and there is no way back. This namespace turns
   it into a usable channel by replying through one of two transports, and
   by keeping the protocol narrow enough that an attacher can implement it
   in any language:

   ```text
   eval:TRANSPORT|CODE-SOURCE

   # TRANSPORT is one of
   discard              # run it, reply nowhere
   tcp:HOST:PORT:TOKEN  # reply written to a socket, TOKEN echoed on the
                        # first line so a concurrent attacher can tell its
                        # own replies apart

   # CODE-SOURCE is one of
   BASE64-CODE          # the code itself, Base64 of its UTF-8 bytes
   tcp:HOST:PORT:TOKEN  # the code read from that socket. The target
                        # connects, echoes TOKEN on the first line, then
                        # reads the code until the attacher closes its
                        # half of the connection.
   ```

   agentArgs without the eval: prefix is not an eval request, so an existing
   -javaagent or -jar invocation keeps behaving exactly as before.

   The reply is one EDN map with these keys:

   ```clojure
   {:token     ;; echoed from the transport, for matching
    :session   ;; session id, usable for a follow-up poll
    :ns        ;; namespace the code ran in
    :value     ;; printed value of the last non-nil form
    :error     ;; printed exception, or nil
    :out       ;; everything written to *out*
    :err       ;; everything written to *err*
    :done      ;; false when the wait expired with the eval still running
   }
   ```

   A :done of false means the session is still live: poll it by sending a
    second request whose code is (snapshot SESSION-ID). Polling costs one
   attach round trip per read, which is the price of loadAgent having no
   return channel. Anything wanting cheaper reads can start a user-supplied
   control plane from its own init script.

   The two directions are symmetric: a socket can carry the code in and the
   reply out. The socket form for the code is not a nicety. The attach
   protocol caps the request, and the cap depends on the protocol version the
   target JVM speaks, not on the attacher's JDK. A v1 target accepts exactly
   three request arguments, each up to 1024 bytes
   (AttachOperation::arg_length_max, checked by the target in
   AttachOperation::RequestReader::read_request), and the client folds the
   agent path and the options into one of them, so the options get
   1024 - len(agentPath) - 1 bytes to spend. A v2 target accepts any number
   of arguments of any length, with the whole request capped at 256KB. The
   JDK drops an oversized request without a word, so the attaching side sees
   only a Premature EOF. Code that travels over a socket keeps the request's
   size independent of the code's size, and a socket exists on every platform
   the JVM runs on, Android included, so nothing has to be written to shared
   storage first."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [nihilite.builder.eval :as ev]
            [nihilite.builder.eval.session :as session])
  (:import [java.io ByteArrayOutputStream]
           [java.net InetSocketAddress Socket]
           [java.util Base64]))

(def ^:const prefix "eval:")

(def ^:const wait-ms-property "nihilite.eval.wait-ms")

(def ^:private default-wait-ms
  "How long one request waits for its eval before replying :done false.

   Settable so a test -- or someone driving a JVM they cannot restart -- can
   make the poll path reachable without waiting half a minute."
  (or (some-> (System/getProperty wait-ms-property) str/trim not-empty
              parse-long)
      30000))

(def ^:const connect-timeout-ms
  "TCP connect budget for both eval sockets. A peer that cannot be reached
   within five seconds is not going to answer this request."
  5000)

(def ^:const read-timeout-ms
  "Per-read SO_TIMEOUT on the code socket. The attacher writes the code and
   closes its half; a peer that goes silent for this long mid-transfer is
   broken. Without the timeout the read would block the Attach Listener
   forever -- agentmain runs on that thread -- and every later attach
   operation, jcmd and jstack included, would wedge with no error anywhere."
  5000)

(def ^:const code-read-budget-ms
  "Total wall-clock budget for one code transfer. SO_TIMEOUT bounds each
   individual read; a peer that drips one byte per timeout would otherwise
   stretch the transfer out indefinitely while never quite blocking."
  30000)

(def ^:const max-code-bytes
  "Upper bound on code read from a socket. The socket form exists to lift the
   code out of the capped attach request, not to stream unbounded data into
   the target's heap; 4 MiB is sixteen times the v2 request cap and orders of
   magnitude past any eval request."
  (* 4 1024 1024))

(def ^:const reply-write-timeout-ms
  "Wall-clock budget for writing one reply. The write runs on a watchdog
   thread because a socket write has no SO_TIMEOUT: a peer that accepts and
   never reads fills the kernel buffers and blocks the write forever, and
   this write runs on the Attach Listener. On timeout the socket is closed,
   which unblocks the writer with a SocketException. The eval has already
   run by then, so losing the reply is the same handled outcome as any other
   transport failure."
  5000)

(defn- b64-decode ^String [^String s]
  (String. (.decode (Base64/getDecoder) s)))

(defn eval-request?
  "True when agentArgs carries an eval request rather than plain agent args."
  [^String args]
  (and (string? args) (.startsWith args ^String prefix)))

(defn- parse-code-source
  "Parses the CODE-SOURCE half of a request.

   BASE64-CODE is the code itself, carried inline. tcp:HOST:PORT:TOKEN means
   the code is read from that socket instead. Base64's alphabet cannot
   contain a colon, so the two forms can never be confused."
  [^String code-source]
  (if (.startsWith code-source "tcp:")
    (let [[_ host port token] (str/split code-source #":" 4)]
      {:kind :tcp
       :host  (or host "127.0.0.1")
       :port  (parse-long (or port "0"))
       :token (or token "")})
    {:kind :inline :code (b64-decode code-source)}))

(defn parse-request
  "Splits agentArgs into {:transport SPEC :code-source SPEC}. Returns nil when
   args is not an eval request, so the caller can fall through to its previous
   behaviour.

   The two halves are parsed independently. TRANSPORT says where the reply
   goes, CODE-SOURCE says where the code comes from, and a request is free to
   use a different mechanism for each -- a socket for the code in, a socket
   for the reply out.

   Parsing does no I/O: the socket form is read later, by read-code!."
  [^String args]
  (when (eval-request? args)
    (let [body (subs args (count prefix))
          cut  (.indexOf ^String body "|")]
      (when (pos? cut)
        (let [code-source (subs body (inc cut))
              ;; Four parts at most, so a TOKEN that contains a colon keeps it
              ;; instead of being cut short. The code source parses the same way.
              [kind & more] (str/split (subs body 0 cut) #":" 4)]
          {:transport (case kind
                        "discard" {:kind :discard}
                        "tcp"     {:kind :tcp
                                   :host  (nth more 0 "127.0.0.1")
                                   :port  (parse-long (nth more 1 "0"))
                                   :token (nth more 2 "")}
                        {:kind :unknown :spec kind})
           :code-source (parse-code-source code-source)})))))

(defn- read-tcp-code!
  "Reads the code from the attacher's socket.

   The target connects, writes the token on the first line so the attacher
   can check it is talking to the agent that answered its request, and then
   reads until the attacher closes its half of the connection. The socket
   form still lifts the code out of the capped attach request (1024 bytes
   per argument on a v1 target, 256KB per request on a v2 one), but the
   transfer itself is bounded three ways, because agentmain runs on the
   Attach Listener and an unbounded block there wedges every later attach
   operation -- jcmd, jstack, jmap, other agents -- until the JVM restarts,
   with no error anywhere. Each read carries an SO_TIMEOUT, the whole
   transfer a wall-clock budget, and the code a size cap; exceeding any of
   them throws, and the attacher sees a failed loadAgent instead of a hung
   one.

   The bytes are decoded once at the end rather than per chunk: a multi-byte
   UTF-8 character split across two reads would otherwise decode as garbage
   in both."
  [{:keys [host port token]}]
  (with-open [sock (Socket.)]
    (.connect sock (InetSocketAddress. ^String host (int port)) connect-timeout-ms)
    (.setSoTimeout sock (int read-timeout-ms))
    (let [out (.getOutputStream sock)]
      (.write out (.getBytes ^String (str token "\n") "UTF-8"))
      (.flush out))
    (let [in   (.getInputStream sock)
          buf  (byte-array 8192)
          baos (ByteArrayOutputStream.)
          deadline (+ (System/nanoTime)
                      (.toNanos java.util.concurrent.TimeUnit/MILLISECONDS
                                (long code-read-budget-ms)))]
      (loop [total 0]
        (when (> (System/nanoTime) deadline)
          (throw (ex-info "eval code transfer exceeded its time budget"
                          {:budget-ms code-read-budget-ms :bytes total})))
        (when (> total max-code-bytes)
          (throw (ex-info "eval code exceeds the socket-transfer cap"
                          {:max-bytes max-code-bytes :bytes total})))
        (let [n (.read in buf)]
          (if (neg? n)
            (String. (.toByteArray baos) "UTF-8")
            (do (.write baos buf 0 n)
                (recur (+ total n)))))))))

(defn read-code!
  "Resolves the CODE-SOURCE half of a request into the code string.

   Split out from parse-request because parsing is pure and the socket form
   has to do I/O. An unknown code source throws: the request asked for
   something this agent cannot provide, and silently evaluating nothing
   would look like a successful no-op."
  [{:keys [kind] :as source}]
  (case kind
    :inline (:code source)
    :tcp    (read-tcp-code! source)
    (throw (ex-info "unknown eval code source" {:code-source source}))))

(defn- await-done
  "Waits up to wait-ms for the session to stop running. Returns the snapshot
   either way; :running? says which happened."
  ([sid] (await-done sid default-wait-ms))
  ([sid wait-ms]
   (session/await-settled sid wait-ms)))

(defn run-request!
  "Evaluates the request's code in a fresh session and returns the reply map.
   A fresh session per request keeps requests independent: two attachers, or
   one attacher asking twice, do not share a namespace.

   The session is closed on the way out ONLY when the eval finished. When it
   did not, the session is left live on purpose: :done false plus a :session
   id is the attacher's handle for coming back, and closing it here would kill
   the polling loop the reply describes. The attacher owns that session from
   then on and should close it when finished."
  [{:keys [code]}]
  (let [sid (ev/open-session)
        s   (do (ev/eval-in sid code)
                (await-done sid))
        done (not (:running? s))
        reply {:session sid
               :ns (:ns s)
               :value (:value s)
               :error (:error s)
               :out (session/stream-text s :out)
               :err (session/stream-text s :err)
               :done done}]
    (when done
      (ev/close-session sid))
    reply))

(defn- send-tcp!
  "Writes the reply to the attacher's socket under a watchdog. The write
   itself runs on a daemon thread and this call waits reply-write-timeout-ms
   for it; on timeout the socket is closed, which unblocks a writer stuck in
   .write with a SocketException. Throwing is safe here: reply! catches,
   logs, and answers :failed, and the eval has already run."
  [{:keys [host port token]} ^String payload]
  (let [sock (Socket.)
        ;; clojure.core/promise is a FUNCTION, not a class: (promise.) would
        ;; try to instantiate a class named promise and die with
        ;; "Unable to resolve classname: promise" on the startup thread.
        done (promise)]
    (try
      (.connect sock (InetSocketAddress. ^String host (int port)) connect-timeout-ms)
      (doto (Thread. (fn []
                       (try
                         (let [out (.getOutputStream sock)]
                           (.write out (.getBytes ^String (str token "\n" payload) "UTF-8"))
                           (.flush out)
                           (deliver done :ok))
                         (catch Throwable t
                           (deliver done t)))))
        (.setDaemon true)
        (.start))
      (let [r (deref done reply-write-timeout-ms :timeout)]
        (if (identical? :ok r)
          :ok
          (throw (ex-info "eval reply write failed or timed out"
                          {:outcome (if (identical? :timeout r)
                                      :timeout
                                      (str r))}))))
      (finally
        ;; Closing unblocks a writer still stuck in .write; a writer that
        ;; already delivered sees a plain socket close after its flush.
        (.close sock)))))

(defn reply!
  "Sends the reply through the transport. A transport that cannot be REACHED
   is logged rather than thrown: the eval already ran, and losing the reply
   must not turn into an agent failure. The client sees the loss as a
   timeout, which is a signal it can act on.

   A transport name this protocol does not implement is a different thing:
   that is a malformed request, and the client is about to wait for a reply
   that can never come. It is raised, so the attacher fails now instead of
   timing out later.

   These two diagnostics go through the logging system rather than *err*
   because they are Nihilite's own failures, not the evaluated code's
   output -- the user's configured backend is where an agent problem
   belongs, and a bare println to *err* is invisible to anyone who
   redirected logging. Logging also flushes, which a bare *err* println
   does not reliably do before System/exit."
  [{:keys [kind] :as transport} ^String payload]
  (case kind
    :discard :ok
    :tcp     (try
               (send-tcp! transport payload)
               (catch Throwable t
                 (log/error t "eval reply failed")
                 :failed))
    (throw (ex-info "unknown eval transport" {:transport transport}))))

(defn handle-args!
  "Entry point for an agent's argument string. Returns nil when the args are
   not an eval request, so the caller can keep its previous behaviour."
  [^String args]
  (if-let [{:keys [transport code-source]} (parse-request args)]
    (let [code  (try
                  (read-code! code-source)
                  (catch Throwable t
                    ;; The Attach Listener surfaces nothing to the attacher
                    ;; beyond a bare loadAgent failure, so the reason a code
                    ;; source could not be read has to land in the target's
                    ;; log or it is lost.
                    (log/error t "eval code source could not be read")
                    (throw t)))
          reply (assoc (run-request! {:code code}) :token (:token transport))]
      (reply! transport (pr-str reply))
      reply)
    nil))
