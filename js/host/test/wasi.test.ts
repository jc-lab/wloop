// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Guests that link C code (QuickJS): rust/conformance-js built for wasm32-wasip1 (Host-provided WASI) and for
// wasm32-unknown-unknown (rquickjs' own libc shim, fed by a raw import). spec/ABI.md Appendix E.
// Build first: see README.md ("Guests with C code").

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { describe, it } from "node:test";
import { Category, Wloop, WloopError, stdImports, type LogLevel, type WloopOptions } from "../src/index.ts";

const wasm = (target: string) =>
  new WebAssembly.Module(
    readFileSync(fileURLToPath(new URL(`../../../target/${target}/release/wloop_conformance_js.wasm`, import.meta.url))),
  );
const WASI = wasm("wasm32-wasip1");
const UNKNOWN = wasm("wasm32-unknown-unknown");

/** Stands in for wloop_http.fetch where a test does not fetch. */
const noHttp = {
  wloop_http: {
    fetch: () => {
      throw new Error("no HTTP in this test");
    },
  },
};

function load(module: WebAssembly.Module, options: WloopOptions = {}) {
  const logs: Array<[LogLevel, string]> = [];
  const w = Wloop.instantiateSync(module, {
    imports: { ...stdImports(), ...noHttp },
    log: (level, msg) => logs.push([level, msg]),
    ...(module === WASI && !options.rawImports ? { wasi: {} } : {}),
    ...options,
  });
  return { w, logs };
}

function assertWloopError(f: () => unknown, category: number, msg: RegExp, code?: number) {
  assert.throws(f, (e: unknown) => {
    assert.ok(e instanceof WloopError, String(e));
    assert.equal(e.category, category, e.message);
    assert.match(e.message, msg);
    if (code !== undefined) assert.equal(e.code, code);
    return true;
  });
}

describe("wasm32-wasip1 guest (QuickJS)", () => {
  it("runs scripts with Host-provided WASI", () => {
    const { w, logs } = load(WASI);
    assert.equal(w.call("ctor_runs"), 1, "_initialize ran exactly once");
    assert.ok(!w.exportNames.includes("_initialize"));
    assert.equal(w.call("js_eval", "1 + 2"), "3");
    assert.equal(w.call("js_eval", '({a: [1, "x"], t: typeof wloop.now()})'), '{"a":[1,"x"],"t":"number"}');
    // Date.now() reads WASI clock_time_get, wloop.now() reads wloop_std.unix_time_ms.
    assert.equal(w.call("js_eval", "Math.abs(Date.now() - wloop.now()) < 5000"), "true");
    assert.equal(w.call("js_eval", "wloop.randomBytes(16).length"), "16");
    assert.equal(w.call("js_eval", "undefined"), "undefined");

    w.call("js_eval", 'console.log("hi", 1); console.error("bad"); 0');
    assert.deepEqual(
      logs.filter(([, m]) => m === "hi 1" || m === "bad"),
      [
        [2, "hi 1"],
        [3, "bad"],
      ],
    );

    assertWloopError(() => w.call("js_eval", "throw new TypeError('boom')"), Category.GUEST, /Error: boom\n\s+at <eval>/, 1);
    assert.equal(w.call("ctor_runs"), 1, "exports are not wrapped with constructors");
  });

  it("shares memory between wasi-libc malloc and the wloop allocator", () => {
    const { w } = load(WASI);
    for (let i = 0; i < 3; i++) {
      assert.equal(w.call("js_eval", "let a = []; for (let i = 0; i < 100000; i++) a.push({i, s: 'v' + i}); a.length"), "100000");
      const big = w.call("js_eval", "'xy'.repeat(1 << 20)") as string;
      assert.equal(big.length, (2 << 20) + 2);
      assert.ok(big.startsWith('"xyxy') && big.endsWith('xy"'));
    }
  });

  it("provides args, environ, random, clocks and stdio", () => {
    const { w, logs } = load(WASI);
    assert.equal(w.call("wasi_args"), "");
    assert.equal(w.call("wasi_env"), "");
    assert.equal(w.call("wasi_stdin"), "");
    assertWloopError(() => w.call("wasi_read_file", "/etc/hostname"), Category.GUEST, /\/etc\/hostname: /);
    const r = w.call("wasi_random", 32) as Uint8Array;
    assert.equal(r.length, 32);
    assert.ok(r.some((b) => b !== 0));
    const now = Number(w.call("wasi_time_ms") as bigint);
    assert.ok(Math.abs(Date.now() - now) < 5000, String(now));

    w.call("wasi_print", "one\ntwo\npart", "err\n");
    assert.deepEqual(
      logs.filter(([, m]) => ["one", "two", "part", "err"].includes(m)),
      [
        [2, "one"],
        [2, "two"],
        [3, "err"],
      ],
      "a partial line waits for its newline",
    );
    w.call("wasi_print", " done\n", "");
    assert.deepEqual(logs.at(-1), [2, "part done"]);
  });

  it("takes args, env, stdin, stdout/stderr sinks and overrides from the wasi option", () => {
    const out: string[] = [];
    const err: string[] = [];
    const dec = new TextDecoder();
    const { w, logs } = load(WASI, {
      wasi: {
        args: ["app", "-v", "two words"],
        env: { B: "2", A: "1=one" },
        stdin: "line 1\nline 2\n",
        stdout: (d) => out.push(dec.decode(d)),
        stderr: (d) => err.push(dec.decode(d)),
        // A fixed wall clock: Date.now() and SystemTime read clock_time_get.
        overrides: (env) => ({
          clock_time_get: (_id: number, _precision: bigint, ptr: number) => {
            new DataView(env.memory.buffer).setBigUint64(ptr, 1234567890123000000n, true);
            return 0;
          },
        }),
      },
    });
    assert.equal(w.call("wasi_args"), "app\n-v\ntwo words");
    assert.equal(w.call("wasi_env"), "B=2\nA=1=one");
    assert.equal(w.call("wasi_stdin"), "line 1\nline 2\n");
    assert.equal(w.call("wasi_stdin"), "", "stdin is read once per instance");
    assert.equal(w.call("wasi_time_ms"), 1234567890123n);
    assert.equal(w.call("js_eval", "Date.now()"), "1234567890123");
    w.call("wasi_print", "out\npartial", "err\n");
    assert.equal(out.join(""), "out\npartial");
    assert.equal(err.join(""), "err\n");
    assert.ok(!logs.some(([, m]) => m === "out" || m === "err"), "given sinks replace the log");

    assert.equal(load(WASI, { wasi: { stdin: new TextEncoder().encode("again") } }).w.call("wasi_stdin"), "again");
  });

  it("is off unless the wasi option is set", () => {
    const imports = { ...stdImports(), ...noHttp };
    assertWloopError(() => Wloop.instantiateSync(WASI, { imports }), Category.NOT_FOUND, /wasi_snapshot_preview1\.\* \(WASI is off: set the wasi option\)/);
    assertWloopError(
      () => Wloop.instantiateSync(WASI, { imports, wasi: {}, rawImports: { wasi_snapshot_preview1: {} } }),
      Category.INVALID_ARGUMENT,
      /not both/,
    );
    assertWloopError(() => Wloop.instantiateSync(WASI, { imports, wasi: { env: { "A=B": "c" } } }), Category.INVALID_ARGUMENT, /wasi\.env/);
    assertWloopError(() => Wloop.instantiateSync(WASI, { imports, wasi: { args: ["a\0b"] } }), Category.INVALID_ARGUMENT, /wasi\.args/);
  });

  it("ends the instance as a trap on proc_exit", () => {
    const { w } = load(WASI);
    assertWloopError(() => w.call("wasi_exit", 3), Category.TRAP, /proc_exit\(3\)/);
    assert.ok(w.poisoned);
  });
});

describe("raw imports", () => {
  it("feeds rquickjs' wasm32-unknown-unknown shim", () => {
    const { w } = load(UNKNOWN, { rawImports: { env: { __rquickjs_host_now_us: () => 1234567890123000 } } });
    assert.equal(w.call("ctor_runs"), 1);
    assert.equal(w.call("js_eval", "Date.now()"), "1234567890123");
    assert.equal(w.call("js_eval", "[1, 2, 3].map(x => x * wloop.randomBytes(1).length)"), "[1,2,3]");
  });

  it("can be built from the instance's memory", () => {
    let memory: WebAssembly.Memory | undefined;
    const { w } = load(UNKNOWN, {
      rawImports: (env) => ({
        env: {
          __rquickjs_host_now_us: () => {
            memory = env.memory;
            return 0;
          },
        },
      }),
    });
    w.call("js_eval", "Date.now()");
    assert.equal(memory, w.memory);
  });

  it("reports missing and invalid raw imports", () => {
    const imports = { ...stdImports(), ...noHttp };
    assertWloopError(() => Wloop.instantiateSync(UNKNOWN, { imports }), Category.NOT_FOUND, /missing imports: env\.__rquickjs_host_now_us/);
    assertWloopError(
      () => Wloop.instantiateSync(UNKNOWN, { imports, rawImports: { env: {} } }),
      Category.NOT_FOUND,
      /env\.__rquickjs_host_now_us \(rawImports\)/,
    );
    assertWloopError(() => Wloop.instantiateSync(UNKNOWN, { imports, rawImports: { wloop: {} } }), Category.INVALID_ARGUMENT, /"wloop"/);
    // A module in rawImports replaces the built-in WASI entirely.
    assertWloopError(
      () => Wloop.instantiateSync(WASI, { imports, rawImports: { wasi_snapshot_preview1: { sched_yield: () => 0 } } }),
      Category.NOT_FOUND,
      /wasi_snapshot_preview1\.fd_write \(rawImports\)/,
    );
  });
});
