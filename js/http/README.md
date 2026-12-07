# @wloop/host-http

The `wloop_http` Host module for [`@wloop/host`](../host): lets a wasm guest built with the Rust crate
[`wloop-http`](../../rust/guest/wloop-http) send HTTP requests, which the host performs with the global `fetch()`.
It is a separate package so that the core runtime carries no HTTP code.

```ts
import { Wloop } from "@wloop/host";
import { httpImports } from "@wloop/host-http";

const wl = await Wloop.instantiate(wasm, {
  imports: httpImports({ allow: ["*.example.com"], defaultTimeoutMs: 10_000 }),
});
```

Options: `allow` (host names, `*.` wildcards, or a predicate), `maxBodyBytes` (default 16 MiB), `defaultTimeoutMs`
(default 30 s), `fetch` (custom implementation; it is always called with `redirect: "manual"`). Errors use category
`HOST` with codes from `HttpErrorCode`; `CONNECT` (5) means the request was not sent. Cancelling the Guest task or
hitting the timeout aborts the in-flight request.

Redirects are followed by this module, not by `fetch`, so every hop is checked against `allow`, and credentials are
dropped when the origin changes. A Guest can ask for `Redirect::Manual` to get the 3xx response itself
(spec/ABI.md Appendix C).

## Development

`@wloop/host` is linked from `../host` and must be built first:

```bash
(cd ../host && npm install && npm run build)
npm install && npm run typecheck && npm test
```
