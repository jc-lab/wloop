// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Runs examples/http-fetch/guest against a local HTTP server.
// Build first: cargo build --release --target wasm32-unknown-unknown -p http-fetch-guest

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createServer, type Server } from "node:http";
import type { AddressInfo } from "node:net";
import { after, before, describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import { Category, Wloop, WloopError, stdImports } from "@wloop/host";
import { HttpErrorCode, httpImports, type HttpOptions } from "../src/index.ts";

const WASM = fileURLToPath(
  new URL("../../../target/wasm32-unknown-unknown/release/http_fetch_guest.wasm", import.meta.url),
);

let module: WebAssembly.Module;
let server: Server;
let base: string;
/** The same server under another origin (host name differs). */
let otherOrigin: string;
let slowAborted = 0;
let inFlight = 0;
let maxInFlight = 0;

before(async () => {
  module = new WebAssembly.Module(readFileSync(WASM));
  server = createServer((req, res) => {
    const url = new URL(req.url!, "http://x");
    if (url.pathname === "/page") {
      const name = url.searchParams.get("name") ?? "page";
      const delay = Number(url.searchParams.get("delay") ?? 0);
      inFlight++;
      maxInFlight = Math.max(maxInFlight, inFlight);
      setTimeout(() => {
        inFlight--;
        res.setHeader("content-type", "text/html");
        res.end(`<html><head><title> ${name} </title></head><body>hi</body></html>`);
      }, delay);
    } else if (url.pathname === "/notitle") {
      res.end("<p>no title</p>");
    } else if (url.pathname === "/missing") {
      res.statusCode = 404;
      res.end("not found");
    } else if (url.pathname === "/slow") {
      const t = setTimeout(() => res.end("<title>slow</title>"), 5_000);
      res.on("close", () => {
        if (!res.writableEnded) {
          clearTimeout(t);
          slowAborted++;
        }
      });
    } else if (url.pathname === "/big") {
      res.end(Buffer.alloc(Number(url.searchParams.get("n")), 0x61));
    } else if (url.pathname === "/echo") {
      const chunks: Buffer[] = [];
      req.on("data", (c) => chunks.push(c));
      req.on("end", () => res.end(`${req.method} ${req.headers["content-type"]} ${Buffer.concat(chunks).toString()}`));
    } else if (url.pathname === "/redirect") {
      res.statusCode = Number(url.searchParams.get("status"));
      res.setHeader("location", url.searchParams.get("to")!);
      res.end("redirecting");
    } else if (url.pathname === "/loop") {
      res.statusCode = 302;
      res.setHeader("location", "/loop");
      res.end();
    } else if (url.pathname === "/inspect") {
      const chunks: Buffer[] = [];
      req.on("data", (c) => chunks.push(c));
      req.on("end", () => {
        const h = (n: string) => req.headers[n] ?? "-";
        res.end(`${req.method} auth=${h("authorization")} cookie=${h("cookie")} type=${h("content-type")} body=${Buffer.concat(chunks)}`);
      });
    } else if (url.pathname === "/drop") {
      req.socket.destroy(); // connection established, request received, no response
    } else {
      res.statusCode = 500;
      res.end();
    }
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  const port = (server.address() as AddressInfo).port;
  base = `http://127.0.0.1:${port}`;
  otherOrigin = `http://localhost:${port}`;
});

after(() => {
  server.closeAllConnections();
  server.close();
});

function load(http: HttpOptions = {}): Wloop {
  return Wloop.instantiateSync(module, { imports: httpImports(http), log: () => {} });
}

async function rejectsWith(p: Promise<unknown>, category: number, code?: number, msg?: RegExp) {
  await assert.rejects(p, (e: unknown) => {
    assert.ok(e instanceof WloopError, String(e));
    assert.equal(e.category, category, e.message);
    if (code !== undefined) assert.equal(e.code, code, e.message);
    if (msg) assert.match(e.message, msg);
    return true;
  });
}

describe("http-fetch example", () => {
  it("fetches a page and extracts the title", async () => {
    const w = load();
    assert.equal(await w.callAsync("fetch_title", `${base}/page?name=Hello%20wloop`), "Hello wloop");
  });

  it("fetches many pages concurrently, keeping order", async () => {
    const w = load();
    maxInFlight = 0;
    const urls = Array.from({ length: 20 }, (_, i) => `${base}/page?name=p${i}&delay=50`);
    const t0 = performance.now();
    const titles = await w.callAsync("fetch_titles", urls);
    const elapsed = performance.now() - t0;
    assert.deepEqual(titles, urls.map((_, i) => `p${i}`));
    assert.ok(maxInFlight > 1, `requests should overlap (max in flight ${maxInFlight})`);
    assert.ok(elapsed < 20 * 50, `took ${elapsed}ms`);
  });

  it("returns per-item errors in a batch", async () => {
    const w = load();
    const r = (await w.callAsync("fetch_titles", [`${base}/page?name=ok`, `${base}/missing`, `${base}/notitle`, "nope://x"])) as unknown[];
    assert.equal(r[0], "ok");
    assert.ok(r[1] instanceof WloopError && r[1].category === Category.GUEST && r[1].code === 404 && /HTTP 404/.test(r[1].message));
    assert.ok(r[2] instanceof WloopError && /no <title>/.test(r[2].message));
    assert.ok(r[3] instanceof WloopError && r[3].category === Category.HOST && r[3].code === HttpErrorCode.INVALID_URL);
  });

  it("POST with body and headers", async () => {
    const w = load();
    assert.equal(await w.callAsync("post_echo", `${base}/echo`, "안녕 wloop"), "200 POST text/plain 안녕 wloop");
  });

  it("guest timeout aborts the in-flight HTTP request", async () => {
    const w = load();
    slowAborted = 0;
    await rejectsWith(w.callAsync("fetch_title_within", `${base}/slow`, 50), Category.TIMEOUT, undefined, /timed out after 50 ms/);
    await new Promise((r) => setTimeout(r, 50));
    assert.equal(slowAborted, 1, "server should see the connection closed");
    assert.deepEqual(w.pending, { guestPromises: 0, hostOps: 0 });
  });

  it("host-side cancellation via AbortSignal", async () => {
    const w = load();
    slowAborted = 0;
    const ac = new AbortController();
    const p = w.invoke("fetch_title", [`${base}/slow`], { signal: ac.signal });
    setTimeout(() => ac.abort(), 30);
    await rejectsWith(p, Category.CANCELLED);
    await new Promise((r) => setTimeout(r, 50));
    assert.equal(slowAborted, 1);
  });

  it("enforces the host allowlist", async () => {
    const w = load({ allow: ["example.com"] });
    await rejectsWith(w.callAsync("fetch_title", `${base}/page`), Category.HOST, HttpErrorCode.DENIED, /not allowed: 127\.0\.0\.1/);
    const w2 = load({ allow: (u) => u.hostname === "127.0.0.1" });
    assert.equal(await w2.callAsync("fetch_title", `${base}/page?name=ok`), "ok");
  });

  it("enforces the body size limit", async () => {
    const w = load({ maxBodyBytes: 1000 });
    await rejectsWith(w.callAsync("fetch_title", `${base}/big?n=5000`), Category.HOST, HttpErrorCode.TOO_LARGE);
  });

  it("reports a refused connection as CONNECT (request not sent)", async () => {
    // A port that was just bound and released: nothing listens there. (Port 1 would not do: fetch blocks it outright.)
    const probe = createServer();
    await new Promise<void>((r) => probe.listen(0, "127.0.0.1", r));
    const port = (probe.address() as AddressInfo).port;
    await new Promise((r) => probe.close(r));
    const w = load();
    await rejectsWith(w.callAsync("fetch_title", `http://127.0.0.1:${port}/`), Category.HOST, HttpErrorCode.CONNECT);
  });

  it("reports a connection dropped after the request as NETWORK", async () => {
    const w = load();
    await rejectsWith(w.callAsync("fetch_title", `${base}/drop`), Category.HOST, HttpErrorCode.NETWORK);
  });

  describe("redirects", () => {
    const req = (w: Wloop, method: string, url: string, headers: [string, string][] = [], body: string | null = null, manual = false) =>
      w.callAsync("request", method, url, headers, body, manual);
    const to = (status: number, target: string) => `${base}/redirect?status=${status}&to=${encodeURIComponent(target)}`;

    it("follows a redirect, keeping credentials on the same origin", async () => {
      const r = await req(load(), "GET", to(302, "/inspect"), [["authorization", "a"]]);
      assert.deepEqual(r, [200, "", "GET auth=a cookie=- type=- body="]);
    });

    it("303 turns a POST into a body-less GET", async () => {
      const r = await req(load(), "POST", to(303, "/inspect"), [["content-type", "text/plain"]], "hi");
      assert.deepEqual(r, [200, "", "GET auth=- cookie=- type=- body="]);
    });

    it("307 keeps the method and body", async () => {
      const r = await req(load(), "POST", to(307, "/inspect"), [["content-type", "text/plain"]], "hi");
      assert.deepEqual(r, [200, "", "POST auth=- cookie=- type=text/plain body=hi"]);
    });

    it("drops credentials when the origin changes", async () => {
      const r = await req(load(), "GET", to(302, `${otherOrigin}/inspect`), [["authorization", "a"], ["cookie", "c=1"]]);
      assert.deepEqual(r, [200, "", "GET auth=- cookie=- type=- body="]);
    });

    it("manual mode returns the 3xx response as is", async () => {
      const r = await req(load(), "GET", to(302, "/inspect"), [], null, true);
      assert.deepEqual(r, [302, "/inspect", "redirecting"]);
    });

    it("checks every redirect target against the allowlist", async () => {
      const w = load({ allow: ["127.0.0.1"] });
      await rejectsWith(req(w, "GET", to(302, `${otherOrigin}/inspect`)), Category.HOST, HttpErrorCode.DENIED, /not allowed: localhost/);
    });

    it("stops after 20 redirects", async () => {
      await rejectsWith(req(load(), "GET", `${base}/loop`), Category.HOST, HttpErrorCode.TOO_MANY_REDIRECTS);
    });
  });

  it("large responses flow into guest memory", async () => {
    const w = load();
    await rejectsWith(w.callAsync("fetch_title", `${base}/big?n=3000000`), Category.GUEST, 404, /no <title>/);
    assert.deepEqual(w.pending, { guestPromises: 0, hostOps: 0 });
  });
});

// One wasm32-wasip1 guest that uses WASI (QuickJS on wasi-libc), wloop_std and wloop_http together (spec Appendix E).
// Build first: see README.md ("Guests with C code").
describe("wasm32-wasip1 guest", () => {
  it("fetches with wloop_http and evaluates the body with QuickJS", async () => {
    const wasi = new WebAssembly.Module(
      readFileSync(fileURLToPath(new URL("../../../target/wasm32-wasip1/release/wloop_conformance_js.wasm", import.meta.url))),
    );
    const w = await Wloop.instantiate(wasi, { imports: { ...stdImports(), ...httpImports() }, wasi: {} });
    const script = 'body.match(/<title>\\s*(.*?)\\s*<\\/title>/)[1] + ":" + wloop.randomBytes(4).length + ":" + (Date.now() > 0)';
    assert.equal(await w.callAsync("js_eval_fetch", `${base}/page?name=Hello`, script), '"Hello:4:true"');
    await assert.rejects(w.callAsync("js_eval_fetch", `${base}/missing`, "body"), (e: unknown) => {
      assert.ok(e instanceof WloopError && e.category === Category.GUEST && /HTTP 404/.test(e.message), String(e));
      return true;
    });
  });
});
