# wloop Kotlin host

A Kotlin/JVM library that runs wloop guests; the normative spec is [`spec/ABI.md`](../spec/ABI.md). The API is in `wloop-host`, and the wasm engine comes from a second artifact:

| Artifact | Engine | Use it when |
|---|---|---|
| `kr.jclab:wloop-host-wasmtime` | [Wasmtime](https://wasmtime.dev) through JNI: wasm compiled to native code. Bundles its library for Linux (glibc 2.28+), macOS 11+ and Windows, on x86_64 and aarch64 | the default choice, and the only fast one for large guests (e.g. a JavaScript engine) |
| `kr.jclab:wloop-host-chicory` | [Chicory](https://chicory.dev): pure JVM, wasm compiled to JVM bytecode (or interpreted) | no native code is allowed, or the platform has no bundled library (e.g. Alpine/musl) |

```kotlin
dependencies {
    implementation("kr.jclab:wloop-host-wasmtime:$wloopVersion")  // brings kr.jclab:wloop-host
    implementation("kr.jclab:wloop-host-http:$wloopVersion")      // optional wloop_http module
}
```

```kotlin
import kr.jclab.wloop.*
import kr.jclab.wloop.http.httpImports // optional: kr.jclab:wloop-host-http

val wl = Wloop.create(wasmBytes) {
    maxPages = 1024 // up to 64 MiB
    imports = imports {
        module("app") {
            function("greet") { name: String -> "hello, $name" }
            async("slow") { ms: UInt ->           // suspend lambda → PROMISE_H
                delay(ms.toLong())                 // this coroutine is cancelled if the Guest cancels or times out
                ms
            }
        }
    } + httpImports { allow = listOf("*.example.com") }
}

wl.use {
    val sum: Int = wl.callAs("add", 1, 2)                       // suspend
    val name = withTimeout(500) { wl.call("lookup_with_timeout", 7u) } // cancellation also cancels the Guest task
    wl.callBlocking("add", 1, 2)                                 // from a regular thread
    wl.callAsync("add", 1, 2).get()                              // Java: CompletableFuture
}
```

## Choosing the engine

`WloopConfig.runtime` names the engine. Left null, the module takes the one named by the `wloop.runtime` system property (`wasmtime` or `chicory`), else the available one with the highest priority on the classpath: Wasmtime if its library loads on this platform, then Chicory. With both artifacts, Chicory is therefore the fallback where Wasmtime cannot run. `WloopModule.runtime` tells which one was picked.

```kotlin
Wloop.create(wasmBytes) {
    runtime = WasmtimeRuntime()                 // kr.jclab.wloop.wasmtime
    // runtime = ChicoryRuntime(compile = true) // kr.jclab.wloop.chicory; compile = false: interpreter
}
```

Both engines behave the same through the API: every test in this directory runs on each. Where they differ:

- **Speed.** HotSpot does not JIT-compile a method over 8000 bytes of bytecode, and Chicory turns each wasm function into one method, so a big function, such as QuickJS's interpreter loop, runs in the JVM interpreter. On the QuickJS benchmark below Wasmtime is 4 to 40 times faster than Chicory and within 1.8x of Node (V8).
- **WASI files.** Chicory can mount directories (`wasi { directories = ... }`); Wasmtime has no file system and rejects them.
- **Native code.** Wasmtime loads a JNI library, extracted to `java.io.tmpdir` on first use (or `-Dwloop.wasmtime.library=/path/to/lib` for your own copy). It needs no JVM flags and no preview features. Each instance's loop thread gets a stack of `maxWasmStack` + 4 MiB; a guest that recurses past `maxWasmStack` (default 4 MiB) traps with "call stack exhausted".

`WasmtimeRuntime` options:

- `signalsBasedTraps` (default false): let Wasmtime catch out-of-bounds accesses with guard pages and signal handlers instead of bounds checks in the generated code. 10 to 35% faster on the benchmark below and compiles twice as fast, but it installs process-wide SIGSEGV/SIGBUS/SIGILL/SIGFPE handlers (vectored exception handlers on Windows) that chain to the JVM's. Off, nothing in the process changes.
- `maxWasmStack` (default 4 MiB), `optimize` (default true; false compiles faster, runs slower).

Benchmarks (`JsBenchTest`: QuickJS in wasm, `rust/conformance-js`, one 20-thread x86_64 machine; median of 6 runs after a first):

| Workload | Chicory (compile) | Wasmtime | Wasmtime, `signalsBasedTraps` | Node 22 (V8) |
|---|---:|---:|---:|---:|
| arithmetic loop (3M iterations) | 21758 ms | 548 ms | 361 ms | 301 ms |
| 50k objects through JSON | 2557 ms | 556 ms | 474 ms | 401 ms |
| SHA-256 of 256 KB in JS | 23550 ms | 682 ms | 592 ms | 445 ms |
| string building and regex | 1142 ms | 183 ms | 159 ms | 109 ms |
| compiling a 1.5 MB QuickJS guest (`WloopModule`) | 1400–2100 ms | 520–590 ms | 225–245 ms | |
| instantiating it again | 2–3 ms | 1–2 ms | 1 ms | |

## How it works

- **Execution thread:** Each instance has one **loop thread** that runs all Guest code (spec chapter 9). `call` may be invoked from any thread or coroutine, and concurrent calls let async exports progress together inside the Guest.
- **Waiting:** The loop works only when events arrive (calls, Host operation completions, cancellations). It spins for only 50 µs before sleeping, then sleeps on `Condition.await`. When the Guest returns `YIELD`, it handles queued events first and then polls again.
- **Cancellation:** If the coroutine that invoked `call` is cancelled (including via `withTimeout`), the Guest task is cancelled with `wloop_cancel`. Host coroutines that task was waiting on are cancelled too, and the `CancellationException` propagates as is.
- **Host functions:**
  - `function` runs directly on the loop thread.
  - `async` runs in the instance's coroutine scope (`Dispatchers.Default`).
  - Typed lambdas convert arguments using the spec 2.7 rules. Use `raw` / `rawAsync` to receive the decoded values as is.
- **trap:** If the Guest traps (panics), the instance becomes poisoned, all pending calls end with `TRAP`, and Host operations are cancelled.
- **Modules and instances:** A single `WloopModule` (parsed and compiled once) can create multiple instances. `close()` it to free a native engine's compiled code before garbage collection would; running instances keep theirs.

`stdImports()` adds the optional `wloop_std` module (secure random bytes and wall-clock time for guests that use the Rust crate `wloop-std`; spec Appendix D): `imports = stdImports() + imports { ... }`.

Guests with C code (spec Appendix E):

- A `wasm32-wasip1` guest needs `wasi { }`; without it, loading fails with `NOT_FOUND`. The Host then gives each instance WASI preview 1 with the `args`, `env` and `stdin` you set (default: none), stdout/stderr to your streams or as lines to `log` (INFO/WARN), and no files unless `directories` mounts some (Chicory only). `proc_exit` ends the instance as a `TRAP`. The Host calls the guest's `_initialize` before anything else. Chicory uses its `WasiPreview1`, and `ChicoryRuntime(wasiOptions = { ... })` adjusts its `WasiOptions.Builder` for anything else; Wasmtime uses a Kotlin implementation of the subset in spec E.2.

  ```kotlin
  wasi { // wasi() for the defaults
      args = listOf("app")
      env = mapOf("LANG" to "C")
      directories = mapOf("/data" to Path.of("data")) // Chicory only
  }
  ```
- `rawImports` takes `RawHostFunction`s, supplied as they are outside the TV ABI: the function receives the guest's `WasmMemory` and its arguments as `Long`s (I32 in the low bits, F32/F64 as raw bits) and returns its results the same way. The signature must match the guest's import. A module named there replaces any TV import of that name; supplying `wasi_snapshot_preview1` implements WASI yourself (leave `wasi` unset then). For example:

  ```kotlin
  rawImports = listOf(
      RawHostFunction("env", "__rquickjs_host_now_us", WasmFuncType(listOf(), listOf(WasmValType.F64))) { _, _ ->
          longArrayOf((System.currentTimeMillis() * 1000.0).toRawBits())
      },
  )
  ```

  On Chicory, a Chicory `HostFunction` converts with `toRawHostFunction()`, e.g. Chicory's own `WasiPreview1` with options of your choice: `rawImports = WasiPreview1.builder().withOptions(...).build().toHostFunctions().map { it.toRawHostFunction() }`.

## Value conversion

| TV | Kotlin (decoded) | Kotlin → TV (encoding) |
|---|---|---|
| UNIT | `null` | `null`, `Unit` |
| BOOL | `Boolean` | `Boolean` |
| I32 / U32 | `Int` / `UInt` | `Byte`·`Short`·`Int` / `UByte`·`UShort`·`UInt` |
| I64 / U64 | `Long` / `ULong` | same |
| F32 / F64 | `Float` / `Double` | same |
| CHAR | `CodePoint` | `CodePoint`, `Char` |
| STRING / BYTES | `String` / `ByteArray` | same |
| LIST | `List<Any?>` | `List`·`Iterable`·`Array`·`Pair`·`Triple`·`IntArray`·`LongArray` |
| STRUCT | `WStruct(codec, data)` | `WStruct` |
| ERROR | `WloopException` (`call` throws it) | `Throwable` |

`callAs<T>` / `convertTo<T>` and typed Host lambdas convert to types such as `List<String>`, `Pair<String, String>`, and nullable (Option).

## Tests

Uses the same conformance guest as the Node and Go hosts. Requires JDK 21, Gradle 8.14 or later, and Rust: the build compiles this platform's Wasmtime JNI library with cargo (`wasmtime/native/`; the release jar carries all six, see `.github/workflows/release.yml`).

```bash
cargo build --release --target wasm32-unknown-unknown -p wloop-conformance -p http-fetch-guest
```

```bash
cd kotlin && ./gradlew test   # every test twice: `test` on Chicory, `testWasmtime` on Wasmtime
```

To test Chicory's interpreter, set `WLOOP_INTERPRETER=1` (about 20x slower). Run benchmarks with `WLOOP_BENCH=1 ./gradlew :wloop-host:test :wloop-host:testWasmtime --tests '*BenchTest*' -i`; `JsBenchTest` needs `rust/conformance-js` built for wasm32-unknown-unknown (see the root README), and `WLOOP_BENCH_WASM=<guest.wasm>` adds compile and instantiate times for that guest.

Call overhead (`BenchTest`, same machine):

| Measurement | Chicory (compile) | Wasmtime |
|---|---:|---:|
| `call("add")` | 6 µs | 4 µs |
| 16-byte string round trip | 12 µs | 11 µs |
| 100 KB round trip | 102 µs | 114 µs |
| async import round trip with no waiting | 97 µs | 104 µs |

Most of the cost comes from waking threads between the calling thread and the loop thread. Reducing it is covered in phase 4.
