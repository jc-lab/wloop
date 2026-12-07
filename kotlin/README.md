# wloop Kotlin host

A Kotlin/JVM library that runs wloop guests on [Chicory](https://chicory.dev) (pure JVM, no native dependencies). By default it compiles wasm to JVM bytecode (the interpreter with `compile = false`); the normative spec is [`spec/ABI.md`](../spec/ABI.md).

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

## How it works

- **Execution thread:** Each instance has one **loop thread** that runs all Guest code (spec chapter 9). `call` may be invoked from any thread or coroutine, and concurrent calls let async exports progress together inside the Guest.
- **Waiting:** The loop works only when events arrive (calls, Host operation completions, cancellations). It spins for only 50 µs before sleeping, then sleeps on `Condition.await`. When the Guest returns `YIELD`, it handles queued events first and then polls again.
- **Cancellation:** If the coroutine that invoked `call` is cancelled (including via `withTimeout`), the Guest task is cancelled with `wloop_cancel`. Host coroutines that task was waiting on are cancelled too, and the `CancellationException` propagates as is.
- **Host functions:**
  - `function` runs directly on the loop thread.
  - `async` runs in the instance's coroutine scope (`Dispatchers.Default`).
  - Typed lambdas convert arguments using the spec 2.7 rules. Use `raw` / `rawAsync` to receive the decoded values as is.
- **trap:** If the Guest traps (panics), the instance becomes poisoned, all pending calls end with `TRAP`, and Host operations are cancelled.
- **Modules and instances:** A single `WloopModule` (parsed and compiled once) can create multiple instances.

`stdImports()` adds the optional `wloop_std` module (secure random bytes and wall-clock time for guests that use the Rust crate `wloop-std`; spec Appendix D): `imports = stdImports() + imports { ... }`.

Guests with C code (spec Appendix E):

- A `wasm32-wasip1` guest needs `wasi { }`; without it, loading fails with `NOT_FOUND`. The Host then gives each instance Chicory's `WasiPreview1` with the `args`, `env` and `stdin` you set (default: none), stdout/stderr to your streams or as lines to `log` (INFO/WARN), and no files. `configure` adjusts the Chicory `WasiOptions.Builder` for anything else, such as a directory. `proc_exit` ends the instance as a `TRAP`. The Host calls the guest's `_initialize` before anything else.

  ```kotlin
  wasi { // wasi() for the defaults
      args = listOf("app")
      env = mapOf("LANG" to "C")
      configure = { withDirectory("/data", Path.of("data")) }
  }
  ```
- `rawImports` takes Chicory `HostFunction`s as they are, outside the TV ABI. A module named there replaces any TV import of that name; supplying `wasi_snapshot_preview1` implements WASI yourself (leave `wasi` unset then). For example, Chicory's own `WasiPreview1` with options of your choice: `rawImports = WasiPreview1.builder().withOptions(...).build().toHostFunctions().toList()`. Another example:

  ```kotlin
  rawImports = listOf(
      HostFunction("env", "__rquickjs_host_now_us", FunctionType.of(listOf(), listOf(ValType.F64))) { _, _ ->
          longArrayOf(java.lang.Double.doubleToRawLongBits(System.currentTimeMillis() * 1000.0))
      },
  )
  ```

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

Uses the same conformance guest as the Node and Go hosts. Requires JDK 21 and Gradle 8.14 or later.

```bash
cargo build --release --target wasm32-unknown-unknown -p wloop-conformance -p http-fetch-guest
```

```bash
cd kotlin && ./gradlew test
```

To test with the interpreter, set `WLOOP_INTERPRETER=1` (about 20x slower). Run benchmarks with `WLOOP_BENCH=1 gradle test --tests '*BenchTest*' -i`.

Benchmarks (4 vCPU container, compiler mode):

| Measurement | Time per call |
|---|---|
| `call("add")` | 12 µs |
| 16-byte string round trip | 16 µs |
| 100 KB round trip | 44 µs |
| async import round trip with no waiting | 46 µs |

Most of the cost comes from waking threads between the calling thread and the loop thread. Reducing it is covered in phase 4.
