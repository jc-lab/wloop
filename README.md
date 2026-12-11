# wloop

A WebAssembly framework that provides Task-based async processing and pooled memory management.
The Guest targets Rust (wasm32); the Host targets Node / Go / Kotlin.

- Design: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- Normative ABI spec: [`spec/ABI.md`](spec/ABI.md)

## Current Status (phase 3, all three hosts done)

| Component | Status |
|---|---|
| ABI v1 spec (TV encoding, memory, ownership, reentrancy rules, async) | Finalized |
| Rust guest crate `wloop` (TV codec, pool allocator, `#[export]`/`#[import]` macros, async runtime) | Done |
| Node host `@wloop/host` (page manager, sync/async export calls, sync/async Host imports, cancellation) | Done |
| Go host [`go/host`](go/host) (wazero, one loop goroutine per instance, `context` cancellation) | Done |
| `wloop_http` Host module, separate from the core: [`@wloop/host-http`](js/http), Go [`wloophttp`](go/host/wloophttp), `kr.jclab:wloop-host-http` ([`kotlin/http`](kotlin/http)) | Done |
| HTTP example (`wloop-http` + Node / Go / Kotlin implementations): concurrent HTTP requests inside wasm | Done → [`examples/http-fetch`](examples/http-fetch) |
| Optional `wloop_std` Host module (secure random bytes, wall clock, getrandom backend): [`wloop-std`](rust/guest/wloop-std) + `stdImports()` / `wloop.StdImports()` in each host | Done |
| Kotlin host [`kotlin`](kotlin) (coroutines; engine: Wasmtime through JNI, or Chicory + bytecode compiler) | Done |
| Guests with C code (spec Appendix E): `wasm32-wasip1` guests with Host-provided WASI, and raw (non-TV) imports for custom OS layers; QuickJS conformance guest [`rust/conformance-js`](rust/conformance-js) | Done |

## Usage

Guest (Rust):

```rust
#[wloop::export]
fn add(a: i32, b: i32) -> i32 { a + b }

#[wloop::import(module = "app")]
unsafe extern "C" {
    fn greet(name: &str) -> String;
}

#[wloop::export]
fn hello(name: String) -> Result<String, wloop::Error> {
    if name.is_empty() { return Err("empty name".into()); }
    Ok(greet(&name))
}

// Async: a Host function may return a Promise, and the Guest awaits it.
#[wloop::import(module = "app")]
unsafe extern "C" {
    async fn lookup(id: u32) -> Result<String, wloop::Error>;
}

#[wloop::export]
async fn lookup_with_timeout(id: u32) -> Result<String, wloop::Error> {
    wloop::rt::timeout(1_000, lookup(id)).await?   // on timeout, the Host operation is cancelled via AbortSignal
}
```

Host (Node):

```ts
import { Wloop, T } from "@wloop/host";

const wl = await Wloop.instantiate(wasmBytes, {
  maxPages: 1024,
  imports: {
    app: {
      greet: (name: string) => `hello, ${name}`,
      lookup: async (id: number, ctx) => (await fetch(`https://example.com/u/${id}`, { signal: ctx.signal })).text(),
    },
  },
});
wl.call("add", 1, 2);                               // 3
wl.call("echo_u32", T.u32(5));                      // with an explicit type
await wl.callAsync("lookup_with_timeout", 7);       // async export
await wl.invoke("lookup_with_timeout", [7], { signal: AbortSignal.timeout(500) });
```

Host (Go):

```go
inst, err := wloop.New(ctx, wasmBytes, wloop.Config{
	MaxPages: 1024,
	Imports: wloop.Imports{"app": {
		"greet":  wloop.Func(func(name string) string { return "hello, " + name }),
		"lookup": wloop.AsyncFunc(func(ctx context.Context, id uint32) (string, error) { return fetchUser(ctx, id) }),
	}},
})
defer inst.Close(ctx)
sum, err := wloop.CallAs[int32](ctx, inst, "add", 1, 2)               // 3
ctx2, cancel := context.WithTimeout(ctx, 500*time.Millisecond)        // when the time is up, the Guest task and the Host operation are cancelled
defer cancel()
name, err := wloop.CallAs[string](ctx2, inst, "lookup_with_timeout", 7)
```

Host (Kotlin):

```kotlin
val wl = Wloop.create(wasmBytes) {
    maxPages = 1024
    imports = imports {
        module("app") {
            function("greet") { name: String -> "hello, $name" }
            async("lookup") { id: UInt -> fetchUser(id) }      // suspend
        }
    }
}
val sum: Int = wl.callAs("add", 1, 2)
val name = withTimeout(500) { wl.call("lookup_with_timeout", 7u) } // on cancellation, the Guest task and the Host coroutine are cancelled too
```

### Guests with C code

A guest that links C code (e.g. QuickJS via `rquickjs`) can be built for `wasm32-wasip1`. Turn WASI on and every Host
fills `wasi_snapshot_preview1` itself; it is off unless you set it. You choose the arguments, environment, stdin and
stdout/stderr (by default: none, empty, and lines to the log); `proc_exit` is a trap, and the guest's `_initialize`
runs first. Imports outside the TV ABI, such as the one rquickjs' `wasm32-unknown-unknown` shim needs, are supplied as
raw imports; supplying `wasi_snapshot_preview1` there implements WASI yourself. See spec Appendix E.

```ts
// wasm32-wasip1
const wl = await Wloop.instantiate(wasiGuestBytes, {
  imports: { ...stdImports(), ...httpImports() },
  wasi: { args: ["app"], env: { LANG: "C" } }, // `{}` for the defaults; also stdin, stdout, stderr, overrides
});

// wasm32-unknown-unknown with rquickjs' shim
const wl2 = await Wloop.instantiate(guestBytes, {
  imports: { ...stdImports(), ...httpImports() },
  rawImports: { env: { __rquickjs_host_now_us: () => Date.now() * 1000 } }, // or (env) => ({ ... }) to reach env.memory
});
```

## Build and Test

Requirements: Rust (wasm32-unknown-unknown target), Node 22.18+, Go 1.25+, JDK 21 + Gradle 8.14+.

```bash
rustup target add wasm32-unknown-unknown
```

```bash
cargo test --workspace
```

```bash
cargo build --release --target wasm32-unknown-unknown -p wloop-conformance -p http-fetch-guest
```

Guests with C code ([`rust/conformance-js`](rust/conformance-js), which embeds QuickJS) are compiled with the clang from
[wasi-sdk](https://github.com/WebAssembly/wasi-sdk) (CI uses wasi-sdk 34), for both wasm targets:

```bash
rustup target add wasm32-wasip1
export WASI_SDK=/opt/wasi-sdk   # wherever wasi-sdk is unpacked
cargo build --release --target wasm32-wasip1 -p wloop-conformance-js
CC_wasm32_unknown_unknown=$WASI_SDK/bin/clang AR_wasm32_unknown_unknown=$WASI_SDK/bin/llvm-ar \
  cargo build --release --target wasm32-unknown-unknown -p wloop-conformance-js
```

```bash
cd js/host && npm install && npm run typecheck && npm run build && npm test
```

```bash
cd js/http && npm install && npm run typecheck && npm test   # needs js/host built first
```

```bash
cd go/host && go test -race ./...
```

```bash
cd kotlin && ./gradlew test
```

## Release

CI (`.github/workflows/ci.yml`) runs every test above on pushes and pull requests.
Pushing a `vX.Y.Z` tag runs CI and then publishes that version (`.github/workflows/release.yml`):

| Package | Registry |
|---|---|
| `@wloop/host`, `@wloop/host-http` | npm (trusted publishing; versions with a `-` suffix go to the `next` dist-tag) |
| `kr.jclab:wloop-host`, `kr.jclab:wloop-host-wasmtime`, `kr.jclab:wloop-host-chicory`, `kr.jclab:wloop-host-http` | Maven Central |

```bash
git tag v0.1.0 && git push origin v0.1.0
```

## License

Apache-2.0 (see [`LICENSE`](LICENSE)). Every source file starts with an SPDX header:

```
// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab
```

Headers are managed by [Apache SkyWalking Eyes](https://github.com/apache/skywalking-eyes) (`license-eye`) with the policy in
[`.licenserc.yaml`](.licenserc.yaml). CI fails if a header is missing or wrong. To have headers inserted automatically on
commit, enable the hook once per clone (it runs `license-eye` through `go run`, so Go is required):

```bash
git config core.hooksPath .githooks
```

Check or fix every file by hand:

```bash
go run github.com/apache/skywalking-eyes/cmd/license-eye@v0.9.0 header check
go run github.com/apache/skywalking-eyes/cmd/license-eye@v0.9.0 header fix
```
