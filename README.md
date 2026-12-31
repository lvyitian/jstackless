# stackless

Stackless coroutines and generators for Java 8, implemented with runtime class generation —
no ASM, no ByteBuddy, no `-javaagent`, no instrumentation.

The single dependency is [unsafe-accessor](https://github.com/Karlatemp/UnsafeAccessor). It hands
the transformer the JVM's own trusted lookup (`MethodHandles.Lookup.IMPL_LOOKUP`) and an
unchecked `setAccessible`, so **no access check applies anywhere**: private members of the
coroutine, members of another package, members of a named module and private members of the JDK
itself are all reachable, with no `--add-opens`, no open package and no security manager
permission.

Write an ordinary method, put `await` where you would block, and the library rewrites that
method's bytecode into a state machine the first time the coroutine is started: locals become
fields, every `await` becomes "remember where I am, hand myself back to the runner, return",
and resuming jumps back to the right place. Nothing stays on a thread stack, so a coroutine can
suspend on one thread and resume on another, and a hundred thousand of them can be alive at once.

The design follows [mzlib's `AsyncFunction`](https://github.com/mzverse/mzlib/blob/main/mzlib-core/src/main/java/mz/mzlib/util/async/AsyncFunction.java)
(`template()` / `await` / `AsyncFunctionRunner` / `BasicAwait` / `GeneratorFunction`), but the
implementation is independent.

## Coroutines

```java
class Fetch extends AsyncFunction<String> {
    protected String template() {
        await(new Sleep(100));                 // does not block a thread
        CompletableFuture<String> page = httpGet("/a");
        await0(page);                          // suspends until the future completes
        return page.join();                    // already complete: does not block
    }
}

CompletableFuture<String> result = new Fetch().start(runner);
```

* `await(BasicAwait)` hands the coroutine back to the runner, which decides when it continues.
* `await0(CompletableFuture<?>)` suspends until the future completes; if it fails, the coroutine
  fails with the same exception.
* `start(AsyncFunctionRunner)` (or `start(Executor)`) starts the coroutine and returns its
  `CompletableFuture`.

Runners:

| runner | behaviour |
| --- | --- |
| `TaskQueue` | single threaded FIFO; nothing runs until `run()` / `runOne()` (handy in tests) |
| `AsyncFunctionRunner.fromExecutor(executor)` | runs coroutines on a plain `Executor`; cannot handle `BasicAwait` |
| `AsyncFunctionRunner.scheduled(scheduledExecutorService)` | `Sleep` becomes a delayed task |

## Generators

```java
Iterator<Integer> squares = new GeneratorFunction<Integer>() {
    protected Void template() {
        for (int i = 0; i < 10; i++)
            await(emit(i * i));
        return null;
    }
}.iterator();
```

A generator is a coroutine driven by an `Iterator`: it runs only while the consumer asks for the
next value and occupies no thread while suspended. It may only `await` its own `emit(...)`;
awaiting a future fails with `IllegalStateException`, because an iterator has no thread to resume
it from. An exception thrown by the body is rethrown from `hasNext()`/`next()`.

## How it works

1. `ClassReader` parses the class file of the class that declares `template()` into a small
   instruction IR (constant pool, labels, exception table, `BootstrapMethods`, constant dynamics).
2. `SubroutineInliner` expands `jsr`/`ret` subroutines, which only pre Java 6 class files still
   contain and which no modern verifier accepts. `SuperTemplateInliner` then copies the body of a
   `super.template()` call into the caller, so the whole template chain becomes one state machine.
3. `Analyzer` runs an abstract interpretation of `template()`: it computes a frame per
   instruction, merges frames at branch targets and exception handlers, tracks how many monitors
   a frame may hold, and rejects what a state machine cannot express.
4. `CoroutineTransformer` emits a new class, `<CoroutineClass>$$Stackless`, which implements
   `CoroutineMachine`. Each local becomes a `$sl$vN` field, each `await` becomes
   "store `$sl$step`, hand myself to the runner, `return`", and `run()` starts with a
   `tableswitch` on `$sl$step`. Whatever the operand stack holds at an await is spilled into
   `$sl$sN` fields and reloaded on resumption. The whole body sits inside a catch-all that
   completes the coroutine's future exceptionally.
5. `ClassWriter` encodes the class, computing `max_stack` and `StackMapTable` frames with the
   same analyzer, so the result verifies on any JVM.
6. `StacklessSupport` defines the class into the user's own runtime package, module and class
   loader through the trusted lookup — `Lookup.defineClass` on Java 9+, `Unsafe.defineClass` on
   Java 8 — and allocates it with `Unsafe.allocateInstance`, so no constructor runs. Only if both
   fail does it fall back to `privateLookupIn`, the protected `ClassLoader.defineClass` and
   finally a child loader.

The generated machine deliberately does **not** extend the coroutine class: javac marks anonymous
classes final, and anonymous classes are the most common way to write a coroutine. It keeps the
user's instance in a `$sl$self` field instead, so the coroutine object keeps its identity and no
constructor has to be replayed.

### What the machine does with code it cannot reach directly

* **Private members, and protected/package private ones from another runtime package**, are
  routed through generated static bridges. A bridge calls a cached `MethodHandle` with
  `invokeExact`, so it costs a direct handle invocation rather than a reflective call with boxing.
  The handles are created once in the machine's `<clinit>`, through the trusted lookup, so the
  member may be private, in another package, in a named module or inside the JDK.
* **`super.m()`** is a plain virtual call when nothing between the coroutine class and the target
  overrides the method; otherwise the bridge resolves it with `MethodHandles.Lookup.findSpecial`
  on the trusted lookup, which needs no open package.
* **Bootstrap method handles** (`invokedynamic` and constant dynamic arguments) that point at
  inaccessible methods, fields or constructors are rewritten to point at the corresponding bridge,
  keeping the handle's type intact.
* **`super.template()`** is inlined rather than called: see below.
* **`synchronized` blocks and methods** work as long as no `await` can execute while the monitor
  is held; the analyzer's monitor depth decides that.
* **Writes to a final field** of another class always go through a bridge, because the JVM refuses
  such a write from any class but the declaring one (`IllegalAccessError`). The bridge writes
  through `Unsafe`, so `final` does not apply - including static final fields, which Java 9+
  refuses to hand out as a setter handle at all, and the trusted final fields of records.

### `super.template()`

A state machine can only suspend inside the body it was generated from, so a call to
`super.template()` used to run the superclass body as an ordinary method and its first `await`
failed with "await0 must be invoked by an async function". `SuperTemplateInliner` copies the
superclass body to the call site instead, and a `super.template()` inside that body is inlined as
well, so any depth of template chain becomes a single machine:

```java
class Base extends AsyncFunction<String> {
    protected String template() throws Throwable {
        await0(done());
        return "base";
    }
}

final class Child extends Base {                     // final, like most coroutine classes
    protected String template() throws Throwable {
        return "child:" + super.template();          // suspends inside the subclass machine
    }
}
```

Three things are arranged around the copy. The receiver is stored into a fresh local that becomes
local 0 of the copied body, and every other local is shifted by the same amount, so the caller's
and the body's locals cannot collide. Whatever the caller already had on the operand stack is
parked in fresh locals too, because an exception the body catches and recovers from clears the JVM
operand stack but leaves locals alone; each `return` of the body stores its result into a local and
jumps past the copy, which reloads the parked values and the result. The body's own exception table
entries are placed in front of the caller's, so an inner handler still wins, while the caller's try
blocks cover the copy automatically.

A superclass `template()` that is `abstract`, `native`, `static` or `synchronized` is rejected with a
`StacklessException` naming the reason - a monitor would be lost - as is an uninitialized object
parked on the caller's operand stack across the call.

## Differences from the mzlib reference

| | mzlib | stackless |
| --- | --- | --- |
| bytecode layer | ASM | own reader / analyzer / writer (no bytecode library) |
| how the class is installed | redefines the user's class in place via `ByteBuddyAgent` / `Unsafe` | defines a separate machine class, no agent or instrumentation |
| coroutine object | replaced by the transformed class | kept as is, held in `$sl$self` |
| super calls in `template()` | work (the transformed class is a subclass) | work, through a virtual call or a `findSpecial` bridge; `super.template()` is inlined so its awaits suspend the subclass machine |
| unsupported code | `VerifyError` / `IllegalAccessError` at runtime | `StacklessException` with an actionable message, before anything runs |
| generator errors | body exception ends the iteration silently | body exception is rethrown from the iterator |

## Limitations

* A monitor cannot span a suspension point: an `await` that may execute while a `synchronized`
  block or a `synchronized` `template()` holds a lock is rejected. This is a JVM rule, not a
  shortcut — the lock belongs to a thread, and a coroutine may resume on another one.
* An uninitialized object (`new` without its constructor yet) cannot be held in a local or on the
  operand stack across an `await`.
* `jsr`/`ret` subroutines are inlined, but a subroutine that is recursive, that can be entered
  by falling into it, that is jumped into from outside, or that is only partly covered by a try
  block is rejected.
* A coroutine class must not be an interface, and `template()` must be a plain instance method
  that returns a value. `final` is otherwise no restriction: a final coroutine class, a final
  `run()`, a final `template()`, a final super method, a final subclass calling `super.template()`
  and final fields all work.

## Access

Everything the transformer does that could be refused by an access check goes through
`stackless.internal.UnsafeAccess`, a thin facade over `io.github.karlatemp.unsafeaccessor.Root`:

| operation | before | now |
| --- | --- | --- |
| opening a `Field` / `Method` / `Constructor` | `setAccessible(true)` — throws `InaccessibleObjectException` in a named module | `Root.openAccess` — writes the `override` flag through `Unsafe` |
| `super` calls | `privateLookupIn` — needs the package to be open | `findSpecial` on the trusted lookup |
| bridge handles | `MethodHandles.lookup().unreflect(...)` | the trusted lookup's `unreflect` |
| defining the machine | `privateLookupIn` / reflective `ClassLoader.defineClass` / child loader | `Lookup.defineClass` (9+) or `Unsafe.defineClass` (8) in the coroutine's own package, module and loader |
| allocating the machine | reflective `sun.misc.Unsafe.allocateInstance` | `Root.allocate` |

The dependency is a hard one: without it on the class path the transformer fails immediately with
a `StacklessException` naming the artifact. Version 1.7.0 is the first release that fixes
CVE-2022-31139, so nothing older is supported.

### Why `final` is bridged instead of rewritten

`final` cannot be removed from a loaded class. `Instrumentation#redefineClasses` - and
`retransformClasses`, which goes through the same check - rejects any redefinition that changes
class, method or field modifiers, on Java 8 and on Java 17 alike:

```
UnsupportedOperationException: class redefinition failed: attempted to change method modifiers
UnsupportedOperationException: class redefinition failed: attempted to change the class modifiers
UnsupportedOperationException: class redefinition failed: attempted to change the schema (add/remove fields)
```

`-XX:+AllowRedefinitionToAddDeleteMethods` does not help either: removing a final method and
adding the same method back without `final` is still reported as a modifier change. Only a
`ClassFileTransformer` that runs *before* the class is loaded can strip `final`, and the machine
never needs it: it bridges around `final` instead of rewriting it.

## Build and test

The library is plain Java 8 source, so `javac` is enough; the one dependency is vendored in
`lib/` (see `lib/NOTICE.md`) so no network and no local Maven repository is needed:

```sh
./build.sh                     # uses JAVA_HOME, or javac/java from PATH
./build.sh /path/to/jdk        # or an explicit JDK
```

`build.sh` compiles `src/main/java` and `src/test/java` and runs six suites:

* `stackless.test.WriterSmoke` — writes classes with the bundled writer and loads them
  (straight line code, branches, try/catch, `tableswitch`, `invokedynamic`).
* `stackless.test.SelfTest` — the behavioural suite: ordering against the reference semantics,
  real suspension, every local type, try/catch/finally, exceptions, lambdas and method
  references, private members, anonymous capture, super calls (plain, overridden and interface),
  synchronized blocks and methods, switch/arrays, loops, multiple instances, 100 concurrent
  sleeping coroutines, five generator cases and the rejection cases.
* `stackless.test.GeneratedCoroutines` — coroutines written directly in bytecode, for what Java
  source cannot express: an await with values on the operand stack, a `jsr`/`ret` subroutine in a
  version 49 class, a constant dynamic, and bootstrap handles to a private field and to a private
  constructor.
* `stackless.test.AccessBypass` — proves that no access check applies: the trusted lookup reads a
  private field of `java.lang.String`, bridges resolve a private method, field and constructor of
  another package and of the JDK, `findSpecial` reaches an overridden super method across
  packages, a class is defined into its neighbour's package and loader, an instance is allocated
  without a constructor, the machine lands in the coroutine's own package, and two generated
  coroutines read `java.lang.String.value` and call the private `ArrayList.outOfBoundsMsg`.
* `stackless.test.FinalModifiers` — everything `final` used to get in the way of: a final coroutine
  class with a final `run()` and a final `template()`, a super call to a final method, and three
  coroutines written in bytecode that write a public static final field, a public final instance
  field, a private final instance field and a final field through a bootstrap handle.
* `stackless.test.SubclassTemplates` — coroutine and generator subclasses whose `template()` calls
  `super.template()`: a final and a non final subclass, three levels of chain, locals of the caller
  and of the super body, the super body's own handler winning over the caller's, the caller's try
  block covering the inlined body, a real suspension inside the super body, a final generator
  subclass whose emits interleave, and the rejection of a synchronized super template.

A `pom.xml` is included for consumers who prefer Maven (packaging a plain jar, source/target 1.8,
one dependency: `io.github.karlatemp:unsafe-accessor:1.7.0`).

Set `-Dstackless.dump=<dir>` to write every generated class file to disk; `javap -v -p` on those
files shows the state machine.

## Layout

```
src/main/java/stackless/            AsyncFunction, AsyncFunctionRunner, BasicAwait, Sleep,
                                   TaskQueue, GeneratorFunction, StacklessException
src/main/java/stackless/internal/   bytecode layer (ClassReader, Analyzer, ClassWriter, Insn,
                                   Label, TryCatch, Type, Consts, Opcodes, ByteOut),
                                   SubroutineInliner, SuperTemplateInliner, CoroutineTransformer,
                                   CoroutineMachine,
                                   StacklessSupport, UnsafeAccess
src/test/java/stackless/test/       SelfTest, GeneratedCoroutines, AccessBypass, FinalModifiers,
                                   SubclassTemplates, WriterSmoke, DebugRead
src/test/java/stackless/test/other/ fixtures in another package, for the access bypass tests
lib/                                unsafe-accessor 1.7.0 and its NOTICE
```
