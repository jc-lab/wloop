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
(default 30 s), `fetch` (custom implementation). Errors use category `HOST` with codes from `HttpErrorCode`.
Cancelling the Guest task or hitting the timeout aborts the in-flight request.

## Development

`@wloop/host` is linked from `../host` and must be built first:

```bash
(cd ../host && npm install && npm run build)
npm install && npm run typecheck && npm test
```
