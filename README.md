# Nihilite

Nihilite lets you hook a JVM method at runtime, from Clojure, without owning
the code that calls it. Point it at a method, give it a function, and that
function runs when the method does.

It ships as a single agent JAR. Start it with `-javaagent:`, or attach it to a
JVM that is already running. There is no `.java` source in this repository.

## What you can do with it

- **See calls into code you do not own.** Install a hook on a JDK or
  third-party method by name and descriptor; your function runs when the
  method is called, with the receiver and the arguments in hand.
- **Change what a method returns.** A `:modify` bridge at `:return` replaces
  the result. The value is narrowed to the target's return type: an integral
  value that does not fit is rejected rather than silently truncated, and a
  non-integral floating-point value narrows as the JVM would narrow it.
- **Stop a method before it runs.** A `:cancel` bridge at `:entry` skips the
  original body.
- **Replace a method body.** A `:redefine` bridge takes the method over
  entirely; its return value becomes the method's result.
- **Change behavior without restarting.** `swap-bridge!` replaces the bridge
  on a live hook, and the next call runs the new one.
- **Attach to a running JVM and evaluate code inside it.** Nihilite opens no
  port of its own; the attaching side drives a session over a socket.
- **Tell "installed" from "actually ran".** `install-status!` reports the
  install side and the runtime side separately, so a hook that registered but
  never fired cannot pass for a working one.
- **Find out what the JVM can do.** `capability-report` is read-only and says
  whether the agent is armed and whether the JVM can redefine classes.

## Build

```sh
clojure -T:build build          # -> target/nihilite.jar, version nightly
```

The `nightly` channel is a moving git tag, not a release. CI force-moves it to
the newest commit on `master`, so it always names the latest build; the jar
itself is in that run's CI artifact.

To build and publish a formal GitHub Release with the JAR and its SHA-256
checksum, use an authenticated GitHub CLI and pass the version explicitly:

```sh
clojure -T:build buildVer :version "a1.0.1"
```

The release title is the bare version string. `buildVer` without `:version`
also builds `nightly` and does not create a release.

## Run

```sh
java -javaagent:target/nihilite.jar -jar your-app.jar
java -Dnihilite.init='(load-file "init.clj")' -javaagent:target/nihilite.jar -jar your-app.jar
```

`-D` properties go **before** `-javaagent`. `nihilite.init` is a Clojure
**form**, not a bare path.

`java -jar nihilite.jar` only prints a stub notice: its `Main-Class` receives
no `Instrumentation`. Weaving requires `-javaagent:` or dynamic attach.

## Hooks

```clojure
(require '[nihilite.builder.api :as api])

(api/install!
  {:id              "fos-write"
   :target-internal "java/io/FileOutputStream"
   :method-name     "write"
   :descriptor      "([BII)V"
   :position        :return
   :action          :observe
   :bridge          (fn [ctx] ...)
   :note            "..."})
```

This targets `FileOutputStream.write` because it is a measured bootstrap-class
example reached through invokedynamic. No method is safe to hook
unconditionally; read [Limits](#limits) before choosing another target. A
runnable version is in [`examples/jdkstdlib/init.clj`](examples/jdkstdlib/init.clj).

`:descriptor` is required and must be a valid JVM method descriptor.
`:position` is `:entry`, `:return`, `:throw`, or `:redefine`; `:action` is
`:observe` (default), `:modify`, `:cancel`, or `:subscriber`.

| position | `:observe` | `:modify` | `:cancel` | `:subscriber` |
| --- | --- | --- | --- | --- |
| `:entry` | yes | no | yes | yes |
| `:return` | yes | yes | no | yes |
| `:throw` | yes | no | no | yes |
| `:redefine` | yes | no | no | no |

A bridge's `:cancel!` on the context marks the event cancelled but never
skips the method body by itself; skipping is the `:cancel` action's job at
`:entry`. The flag stops the remaining hooks in the bucket at `:return`
only; at `:entry` and `:throw` the walk runs to the end regardless.

A rejected combination throws an `ex-info` carrying a `:nihilite/kind`, so a
caller can branch on the kind instead of matching on the message:
`:nihilite/modify-requires-return`, `:nihilite/cancel-requires-entry`,
`:nihilite/subscriber-requires-entry`, `:nihilite/invalid-action-on-throw`,
and `:nihilite/invalid-action-on-redefine`.

- `:arity` is optional and derived from the descriptor. A contradictory value
  throws `:nihilite/arity-descriptor-mismatch`.
- `:tag` is an optional, non-empty opaque bookkeeping label stored on the spec
  and returned by `api/lookup`. There is no query-by-tag API.
- A custom action added by `api/register-action!` is accepted by `install!`
  and runs as `:observe` when the dispatch layer does not recognise it.

Most bridges receive one `HookEvent` containing the receiver, the arguments,
the return or throw state, the cancellation controls, `:thread-name`,
`:timestamp-ns`, and a sequence number. A `:redefine` bridge instead receives
`(self, args, method-name)`, and its return value replaces the original method
result. `:modify` and `:redefine` values are checked and narrowed to the
target's return type; an integral value that does not fit is rejected rather
than silently truncated, and a non-integral floating-point value narrows as
the JVM would narrow it.

When the target class is already loaded, `install!` verifies the target method
without loading additional classes. A missing method or descriptor mismatch is
rejected before registration; an unloaded target may load and weave later.

`:redefine` installation uses a fixed 5000 ms dispatcher timeout, then throws
`:nihilite/redefine-dispatcher-unavailable` without leaving a partial
registration. Full validation and return-value contracts live in
[`nihilite.builder.api`](src/main/clojure/nihilite/builder/api.clj).

| verb | purpose |
| --- | --- |
| `(api/install! spec)` | install or replace a hook |
| `(api/uninstall! id)` | remove the hook and retransform |
| `(api/lookup id)` | return the registered spec, or nil |
| `(api/list-specs)` | list registered ids |
| `(api/install-status! id)` | read install and runtime counters |
| `(api/swap-bridge! id f)` | replace a live bridge |
| `(api/register-action! :kw)` | register a custom action |
| `(api/registered-actions)` | list accepted actions |
| `(api/unregister-action! :kw)` | remove a custom action |
| `(api/capability-report)` | inspect JVM and agent capabilities |

`install-status!` separates installation (`:registered?`, `:woven-count`,
`:pending?`, `:target-loader`, `:last-error`) from runtime counts (`:fired`,
`:modified`, `:cancelled`, `:exceptions`). A non-zero `:woven-count` proves
rewriting, not execution; check `:fired` only after calling the target.
`capability-report` diagnoses why a hook is pending without changing JVM state.

## Limits

A hook is unsafe when the advice machinery itself needs the hooked method.
Measured outcomes on JDK 27 include:

| Target | Outcome |
| --- | --- |
| `java.io.FileOutputStream.write([BII)V` | fires, re-entrancy cut |
| `java.util.zip.ZipFile.getEntry` | fires once on a real ZIP entry |
| `java.io.FileInputStream.read([BII)I` | classpath-dependent, unreliable |
| `java.lang.Object.hashCode()I` | installs, **never fires** — the target is native |
| `java.lang.String.length()I` / `hashCode()I`, `java.lang.Object.equals(Object)` | StackOverflowError |
| `java.lang.StringBuilder.append(String)` | JVM assertion failure, then StackOverflowError |
| `java.lang.ClassLoader.loadClass(String)` | ClassCircularityError at install time |

`java.util.BitSet` (`isEmpty` / `size` / `cardinality` / `get`) fires at all
four positions.

"Registers but never fires" can look like success. See
[docs/hook-limits.md](docs/hook-limits.md) for the measurements and failure
analysis.

## Evaluating code in an attached JVM

`VirtualMachine.loadAgent` accepts one argument string:

```text
eval:TRANSPORT|CODE-SOURCE
```

The transport is `discard` or `tcp:HOST:PORT:TOKEN`. Code is inline Base64 or
read from a TCP socket; the socket form keeps the code's size out of the
attach request, which the target JVM caps at 1024 bytes per argument on a v1
target and 256KB per request on a v2 one. The limit follows the target's
protocol version, not the attacher's JDK. Replies are EDN maps containing
`:value`, `:out`, `:err`, `:error`, `:session`, and `:done`.

Inside the target, `nihilite.builder.eval` provides `open-session`, `eval-in`,
`snapshot`, `interrupt`, and `close-session`. The protocol is polling, not
streaming, and Nihilite opens no server port. See
[docs/eval-protocol.md](docs/eval-protocol.md) for wire and session semantics.

## Examples

Build the JAR first. Init-style examples use this command shape:

```sh
java -Dnihilite.init='(load-file "examples/jdkstdlib/init.clj")' \
     -javaagent:target/nihilite.jar -jar your-app.jar
```

| Example | Shows |
| --- | --- |
| [`jdkstdlib`](examples/jdkstdlib/init.clj) | public API against a JDK bootstrap method |
| [`hotrewrite`](examples/hotrewrite/init.clj) | live bridge replacement |
| [`positions`](examples/positions/init.clj) | entry, return, throw, and redefine |
| [`lifecycle`](examples/lifecycle/init.clj) | install, inspect, swap, uninstall, and cleanup |
| [`actions`](examples/actions/init.clj) | observe, modify, cancel, and subscriber |

For dynamic attach and eval:

```sh
clojure examples/dynamic_attach_eval.clj <pid> target/nihilite.jar
```

See [examples/README.md](examples/README.md) for prerequisites, observable
output, and the CI check for each example.

## Tests

```sh
clojure -T:build check
```

The check runs one contract test and 21 driver passes against real
`Instrumentation`. See [docs/drivers.md](docs/drivers.md) for what each driver
proves.

## License

BSD 2-Clause.
