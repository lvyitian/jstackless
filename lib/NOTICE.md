# Third party dependency

| file | artifact | license |
| --- | --- | --- |
| `unsafe-accessor-1.7.0.jar` | `io.github.karlatemp:unsafe-accessor:1.7.0` | MIT |

* Upstream: https://github.com/Karlatemp/UnsafeAccessor
* Downloaded from: https://repo1.maven.org/maven2/io/github/karlatemp/unsafe-accessor/1.7.0/unsafe-accessor-1.7.0.jar
* sha256: `3446c3cedcaf57fe8d969c414754edcce9baab2e4ec412ff52c9d7052a29a768`
* Compiled for Java 8 (class file major version 52), no transitive dependencies.

The jar is vendored so `./build.sh` works without a network or a local Maven repository;
`pom.xml` declares the same coordinates for Maven users.

Version 1.7.0 is the first release that fixes CVE-2022-31139, which affects 1.4.0 - 1.6.2.
Do not downgrade below 1.7.0.

## What stackless uses it for

* `Root.getTrusted()` - `MethodHandles.Lookup.IMPL_LOOKUP`, used for `findSpecial`
  (super calls), for every `unreflect`/`unreflectGetter`/`unreflectSetter`/
  `unreflectConstructor` of a bridge, and to define the generated machine class into the
  coroutine's own package, module and class loader.
* `Root.openAccess(member)` - sets the `override` flag of a `Field`, `Method` or
  `Constructor` through `Unsafe`, so no module or package has to be open.
* `Root.allocate(Class)` - `Unsafe.allocateInstance`, to create the machine without
  running a constructor.
