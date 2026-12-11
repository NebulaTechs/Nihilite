# Hook limits

There is no method that is safe to hook unconditionally, but the unsafe
methods do not fail through one mechanism. Some overflow before the advice
body is entered, so `nihilite.trainer.advice/reentrancy-guard` is never
consulted. The guard only cuts re-entry from a bridge that calls its own
target, after the advice body has already started.

The measured categories are:

- **JVM or bootstrap boundary.** `String.hashCode` and `Object.equals` both
  overflow before the advice body is entered, but through different cycles.
  `String.length`, `StringBuilder.append`, and install-time
  `ClassLoader.loadClass` remain unsafe in the older characterisation.
- **Native target.** `Object.hashCode` is declared `native` and has no Java
  method body for entry advice to replace. It installs, but cannot fire.
- **Classpath-dependent.** `FileInputStream.read`. It is the byte path by which
  a `.class` or `.clj` file on a classpath *directory* becomes a `Class`
  (`BuiltinClassLoader.findClassOnPathOrNull` → `Resource.getBytes` →
  `read`). JDK classes come from the module image and jar entries come through
  `ZipFile` + `Inflater`, neither of which touches it.

`ZipFile.getEntry` is not in an unsafe category: once its hammer calls the
method on a real archive, it installs and fires.

## Phase 0 measurement: where the cycle actually closes

The previous account attributed the overflow to the advice stub resolving its
forwarder var by name, then to the indy linking map. A JDK 27 JFR capture on
JDK 27.0.1.1 rules both out as the direct cause for `String.hashCode`:

- The recording contains 1,177 execution samples and 53 Java error events.
  None contains `HookAdvice.onEntry`, `hk_onEntry`, `lookup_spec`, or
  `linking_map`.
- Supplementary 1,024- and 2,048-frame recordings and 53 complete SIGQUIT
  thread dumps (1,115 thread stacks) also contain no advice entry. The
  absence is therefore not a sampling-window artefact.
- `clojure.lang.RT.var`, `Var.intern`, and `Symbol.intern` appear only in
  Clojure startup/compiler stacks before the hostile window. They are not on
  the failing path.
- The complete failing cycle is:

  ```text
  MethodHandleNatives.linkMethodHandleConstant
  → String.hashCode
  → Objects.hashCode
  → ArraysSupport.hashCode
  → Arrays.hashCode
  → Objects.hash
  → MemberName.hashCode
  → ConcurrentHashMap.get
  → MethodHandles$Lookup.linkMethodHandleConstant
  ```

  The JVM hashes the `MemberName` while resolving a method-handle constant;
  that hash calls the hooked `String.hashCode`, which resolves another
  method-handle constant and repeats the cycle. The advice body is never
  entered.

`Object.equals` has a separate, measured cycle. Its exact-receiver hammer
overflows through the indy bootstrap:

```text
Object.equals
→ ImmutableCollections$Set12.contains
→ Module.allows
→ Reflection.verifyModuleAccess
→ Reflector.canAccess
→ Reflector.invokeNoArgInstanceMember
→ nihilite.trainer.indy$linking_map
→ iab-bootstrap
→ IndyAgentBootstrap.bootstrap
→ MethodHandleNatives.linkCallSite
→ Object.equals
```

Here the failure is in the reflective access check around `ThreadLocal.get`
before the linking map performs a key lookup. It is not the map key's
`hashCode`, and replacing the map with an `IdentityHashMap` would not remove
this cycle.

These measurements invalidate the proposed identity-key experiment as a fix
for the measured targets. The next change must target the actual cycle rather
than a nearby hash operation.

## Measured boundary

JDK 27.0.1.1 for the corrected exact-target hammers; each target through the
production `install!` path in its own JVM:

```sh
clojure -T:build hostile-target-driver                # all of them
HOSTILE_TARGET_INDEX=3 clojure -T:build hostile-target-driver
HOSTILE_TARGET_INDEX=-1 clojure -T:build hostile-target-driver   # backwards
clojure -T:build hostile-safe-driver                  # the three that cannot SOE
```

The index is an environment variable, not an argument: `clojure -T:build`
does not forward positional arguments to the task. The last `HOSTILE_BEGIN`
line in the log names whichever target killed the JVM.

`hostile-safe-driver` runs the same table in `HOSTILE_MODE=safe`, which keeps
only the three targets that cannot overflow the stack and asserts on them. It
is the form `check` runs. It asserts that installing on each neither throws nor
reports an empty woven count, and that `FileOutputStream.write` and the
corrected `ZipFile.getEntry` hammer really fire. It deliberately does **not**
assert that `Object.hashCode` fires: `java.lang.Object.hashCode` is native and
has no Java method body for entry advice to enter.

| Target | Outcome |
| --- | --- |
| `java.io.FileOutputStream.write([BII)V` | fires, re-entrancy cut |
| `java.io.FileInputStream.read([BII)I` | classpath-dependent — see below |
| `java.lang.Object.hashCode()I` | installs, reports woven count 1, **never fires**; the target is native |
| `java.util.zip.ZipFile.getEntry` | installs, reports woven count 1, **fires once** on a real ZIP entry |
| `java.lang.String.length()I` | StackOverflowError |
| `java.lang.String.hashCode()I` | StackOverflowError |
| `java.lang.Object.equals(Object)` | StackOverflowError |
| `java.lang.StringBuilder.append(String)` | JVM assertion failure in `libinstrument`, then StackOverflowError |
| `java.lang.ClassLoader.loadClass(String)` | `ClassCircularityError` at install time |
| `java.util.zip.Inflater.inflate([B)I` | in the driver's table, not measured — the hammer's gzip stream does not match a default `Inflater` |

`java.util.BitSet` (`isEmpty` / `size` / `cardinality` / `get`) fires at all
four positions, but it is not in this table's source: it is measured by
`clojure -T:build prod-bootstrap-driver`, which is where the four-position
matrix lives. The two passes answer different questions — this one looks for
targets that defeat the machinery, that one for targets that survive it.

"Registers but never fires" is the failure mode to watch for. `install!` returns
a woven count and nothing throws, so every driver asserts a real firing rather
than a successful install whenever the target has a Java method body. The
`Object.hashCode` row is the explicit exception: it is a native method. The
earlier `ZipFile.getEntry` "never fires" row was a harness mismatch — it opened
and closed an archive without ever calling `getEntry`.

One route to it is now closed. The `:descriptor` decides which loaded method a
hook matches — ByteBuddy matches on it and `nihilite.builder.registry.index` keys its
buckets by it — so a descriptor that is not a valid JVM method descriptor used
to register successfully and then match nothing. `install!` now rejects one
with `:nihilite/bad-descriptor`, checked at install time rather than left to
surface as silence. The targets measured above all had correct descriptors; the
untestable ones (a method that cannot be hooked) still cannot.

## FileInputStream.read, in detail

Its outcome is a function of the classpath shape, not of the method. Same code,
same driver:

| Classpath | Outcome |
| --- | --- |
| directories (`src/main/clojure`, `target/classes`) | registers, never fires (4/4); StackOverflowError on other runs |
| jar only (`target/nihilite.jar` + `target/test-classes`) | fires every run, 1–2 calls, no overflow |

In the never-fires case the advice is never entered at all. That was
established by temporarily inserting an `AtomicLong` counter as the first
statement of `nihilite.trainer.advice/hk-onEntry` — before the guard, before
`lookup-spec` — and watching it stay at 0 across every run while the hooked
method returned bytes normally and `install!` still reported success. The
counter is not in the tree now; the characterisation driver's `:fired 0` is
the standing evidence for the same thing. So this is not "advice ran but the
spec did not match" — the guard was never consulted and `lookup-spec` was
never reached. The call site is woven but its invokedynamic is never linked.
This is the same silent shape recorded when the BitSet `redefine` bridge was
fixed in `26ad354`.

Two hypotheses were ruled out rather than left standing:

- **JIT inlining.** No. Every measurement is on the `premain` path about 1.3s
  in, before any meaningful compilation, and a late-install experiment (cold,
  warm 2M calls with `-XX:-TieredCompilation`, warm with default JIT) returned
  `fired 0` in all three arms. - **The method being loaded too late.** No.
  `:loader :bootstrap` in `install-status!` is itself the proof the class is
  loaded — the target loader does `Class/forName` first and only reports
  `:unloaded` when that throws.

Neither the JVM's nor this API's behaviour is reliable here, so a hook on
`FileInputStream.read` cannot carry a test, let alone an example. The example
set uses `FileOutputStream.write` instead.

## The uninstall window

`uninstall!` removes the spec from the registry *before* it retransforms the
target class, and the removal has to come first: the transformer reads the
registry as its input, so a spec still in the registry would be re-woven and
the uninstall would do nothing. Between those two steps the spec is absent
from the registry while the bytecode still carries the advice.

That window is measured, not assumed:

```sh
clojure -T:build uninstall-race-driver
```

The driver parks a call *inside* the advice, performs the uninstall while
that call is in flight, and then releases it. Measured on JDK 27:

| Observation | Result |
| --- | --- |
| the uninstall window | ~20–24 ms |
| a call that arrives during the window | finds no spec, is skipped, the target method runs normally |
| a call that was already inside the advice | runs the old bridge to completion |
| `:fired` after that stale fire | 0 |

The last row is the one that matters. `stats/remove-stats` drops the counter
record before the retransform, and `stats/bump-fired!` is
`(when-let [r (get-stats spec-id)] (swap! (:fired r) inc))` — with the record
gone the increment is a no-op. So the fire happened and the registry has no
record of it. `install-status!` then reports `:registered? false` and
`:fired 0`, which is self-consistent with the registry and inconsistent with
the history.

The driver asserts the shape, not a count: the stale bridge must run, the
counter must read 0 afterwards, and `lookup` must return nil. A control
phase runs the same bridge without parking it and asserts `:fired` is 1,
which is what rules out the alternative explanation that the counter never
counts anything.

The window is a property of the current design, not a defect in it: the
ordering is required, and the JVM cannot un-run bytecode that is already
executing. What the measurement buys is that the boundary is documented
rather than re-discovered, and that the size of the window is known. Closing
it would mean draining in-flight calls before the removal, which is a
larger change than the problem currently warrants.
