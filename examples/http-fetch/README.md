# Example: Async HTTP Inside wasm

A guest written in Rust sends HTTP requests with `wloop-http`, while the actual transport is handled by the Host (Node's `fetch`, Go's `net/http`, Kotlin's `java.net.http.HttpClient`).
The same wasm file runs unchanged on all three hosts.
Multiple requests run concurrently, and on timeout or cancellation the in-flight HTTP requests are aborted as well.

```
guest (Rust, wasm)                         host (Node / Go / Kotlin)
fetch_titles(urls) ──► join_all ──► wloop_http.fetch ×N ──► fetch() / http.Client.Do ×N (concurrently)
        ▲                                     │ PROMISE_H
        └──── wloop_resolve ◄──── response ◄───┘
```

## Run

```bash
cargo build --release --target wasm32-unknown-unknown -p http-fetch-guest
```

```bash
node examples/http-fetch/node/main.ts https://example.com https://www.rust-lang.org
```

```bash
go run ./examples/http-fetch/go https://example.com https://www.rust-lang.org
```

```bash
cd examples/http-fetch/kotlin && gradle run --args="https://example.com https://kotlinlang.org"
```

## Guest export

| export | Description |
|---|---|
| `fetch_title(url) -> Result<String>` | the page's `<title>` |
| `fetch_titles(urls) -> Vec<Result<String>>` | requests all URLs concurrently |
| `fetch_title_within(url, limit_ms)` | time limit; the request is cancelled if it is exceeded |
| `post_echo(url, body)` | POST request, then `"<status> <body>"` |

Tests: `js/host/test/http.test.ts`, `go/host/http_test.go`, `kotlin/host/src/test/kotlin/kr/jclab/wloop/HttpTest.kt` (using a local HTTP server).
