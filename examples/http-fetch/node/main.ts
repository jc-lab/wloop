// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop example: fetches the <title> of multiple pages concurrently inside wasm (Rust).
//
//   cargo build --release --target wasm32-unknown-unknown -p http-fetch-guest
//   cd examples/http-fetch/node && npm install && node main.ts https://example.com https://www.rust-lang.org

import { readFileSync } from "node:fs";
import { Wloop, WloopError } from "@wloop/host";
import { httpImports } from "@wloop/host-http";

const wasm = readFileSync(new URL("../../../target/wasm32-unknown-unknown/release/http_fetch_guest.wasm", import.meta.url));

const wl = await Wloop.instantiate(wasm, {
  imports: httpImports({ defaultTimeoutMs: 10_000 }),
  log: (level, msg) => level >= 2 && console.error(`[guest] ${msg}`),
});

const urls = process.argv.slice(2);
if (urls.length === 0) urls.push("https://example.com", "https://www.rust-lang.org", "https://nodejs.org");

const t0 = performance.now();
const results = (await wl.callAsync("fetch_titles", urls)) as Array<string | WloopError>;
const ms = Math.round(performance.now() - t0);

for (const [i, r] of results.entries()) {
  console.log(r instanceof WloopError ? `✗ ${urls[i]}  →  ${r.categoryName}: ${r.message}` : `✓ ${urls[i]}  →  ${r}`);
}
console.log(`\n${urls.length} pages fetched concurrently from inside wasm in ${ms} ms`);
const s = wl.stats();
console.log(`guest memory: ${s.committedPages} pages committed, ${s.allocatedPages} in use, ${s.growCount} grows`);
