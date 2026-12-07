// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Runs rust/conformance on the Node host.
// Build first: npm run build:guest

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { before, describe, it } from "node:test";
import { Category, Codec, Kind, PAGE, T, Wloop, WloopError, WloopStruct, type LogLevel } from "../src/index.ts";
import { CONFORMANCE_WASM as WASM, appImports } from "./fixtures.ts";

let module: WebAssembly.Module;
const logs: Array<[LogLevel, string]> = [];

function load(maxPages?: number): Wloop {
  return Wloop.instantiateSync(module, {
    maxPages,
    log: (level, msg) => logs.push([level, msg]),
    imports: appImports(),
  });
}

/** alloc_stats result with the same structure. */
function allocStats(w: Wloop) {
  const [spans, cachedSpans, spanPages, largeRuns, largePages, smallSlots, pageRequests, pageReleases] =
    w.call("alloc_stats") as number[];
  return { spans, cachedSpans, spanPages, largeRuns, largePages, smallSlots, pageRequests, pageReleases };
}

/** The page count held by the Guest allocator must equal the pages allocated by the Host page manager. */
function assertPagesBalanced(w: Wloop) {
  // alloc_stats records the stats and then allocates the result Vec. Call it once first to create the span it needs.
  allocStats(w);
  const g = allocStats(w);
  const h = w.stats();
  assert.equal(g.spanPages + g.largePages, h.allocatedPages, "guest/host page accounting mismatch");
  assert.equal(h.basePages + h.grownPages, w.memory.buffer.byteLength / PAGE, "guest must not call memory.grow itself");
}

before(() => {
  module = new WebAssembly.Module(readFileSync(WASM));
});

describe("instantiation", () => {
  it("exposes user exports only", () => {
    const w = load();
    assert.ok(w.has("add"));
    assert.ok(!w.exportNames.some((n) => n.startsWith("wloop_")));
    assert.equal(w.arity("sum16"), 16);
  });

  it("fails clearly when an import is missing", () => {
    assert.throws(
      () => Wloop.instantiateSync(module, { imports: { app: { greet: () => "" } } }),
      (e: unknown) => e instanceof WloopError && e.category === Category.NOT_FOUND && /app\.add/.test(e.message),
    );
  });

  it("async instantiate works too", async () => {
    const w = await Wloop.instantiate(readFileSync(WASM), { imports: appImports() });
    assert.equal(w.call("add", 2, 3), 5);
  });
});

describe("scalars", () => {
  const w = () => load();

  it("i32 / u32 / bool / char / f32", () => {
    const x = w();
    assert.equal(x.call("add", 40, 2), 42);
    assert.equal(x.call("add", 2147483647, 1), -2147483648);
    assert.equal(x.call("echo_i32", -7), -7);
    assert.equal(x.call("echo_u32", 4294967295), 4294967295);
    assert.equal(x.call("echo_bool", true), true);
    assert.equal(x.call("echo_bool", false), false);
    assert.equal(x.call("echo_char", T.char("한")), "한");
    assert.equal(x.call("echo_char", T.char("😀")), "😀");
    assert.equal(x.call("echo_f32", T.f32(1.5)), 1.5);
    assert.equal(x.call("nothing"), undefined);
  });

  it("i64 / u64 inline and boxed", () => {
    const x = w();
    for (const v of [0n, -1n, 2147483647n, -2147483648n, 2147483648n, -(2n ** 63n), 2n ** 63n - 1n]) {
      assert.equal(x.call("echo_i64", v), v, `i64 ${v}`);
    }
    for (const v of [0n, 4294967295n, 4294967296n, 2n ** 64n - 1n]) {
      assert.equal(x.call("echo_u64", v), v, `u64 ${v}`);
    }
    assert.equal(x.call("echo_i64", 2 ** 40), 2n ** 40n, "safe integer number → I64");
  });

  it("f64 is boxed and exact", () => {
    const x = w();
    for (const v of [0.1, -1e308, Number.MIN_VALUE, Infinity]) assert.equal(x.call("echo_f64", v), v);
    assert.ok(Number.isNaN(x.call("echo_f64", NaN)));
    assert.equal(x.call("echo_f64", 3), 3, "integer → f64 conversion (spec 2.7)");
  });

  it("encodes JS values to the expected kinds", () => {
    const x = w();
    const kinds: Array<[unknown, number]> = [
      [undefined, Kind.UNIT],
      [null, Kind.UNIT],
      [true, Kind.BOOL],
      [1, Kind.I32],
      [3000000000, Kind.U32],
      [2 ** 40, Kind.I64],
      [0.5, Kind.F64],
      [1n, Kind.I64],
      [2n ** 64n - 1n, Kind.U64],
      ["s", Kind.STRING],
      [new Uint8Array(1), Kind.BYTES],
      [[1], Kind.LIST],
      [{ a: 1 }, Kind.STRUCT],
      [T.u32(1), Kind.U32],
      [T.f32(1), Kind.F32],
      [T.char("x"), Kind.CHAR],
    ];
    for (const [v, k] of kinds) assert.equal(x.call("kind_of", v), k, `kind of ${String(v)}`);
  });

  it("applies the numeric coercion rules (spec 2.7)", () => {
    const x = w();
    assert.equal(x.call("echo_u32", 5), 5, "I32 → u32");
    assert.equal(x.call("echo_i64", 7), 7n, "I32 → i64");
    assertWloopError(() => x.call("echo_u32", -1), Category.INVALID_ARGUMENT, /out of range for u32/);
    assertWloopError(() => x.call("echo_i32", 3000000000), Category.INVALID_ARGUMENT, /out of range/);
    assertWloopError(() => x.call("echo_bool", 1), Category.INVALID_ARGUMENT, /expected BOOL, got I32/);
    assertWloopError(() => x.call("echo_i32", "1"), Category.INVALID_ARGUMENT, /argument 0 \(v\)/);
  });

  it("passes 16 arguments", () => {
    const x = w();
    assert.equal(x.call("sum16", ...Array.from({ length: 16 }, (_, i) => i + 1)), 136);
  });
});

describe("variable-length values", () => {
  it("strings (short, empty, unicode)", () => {
    const x = load();
    assert.equal(x.call("echo_string", "hello"), "hello");
    assert.equal(x.call("echo_string", ""), "");
    assert.equal(x.call("echo_string", "안녕 🌏"), "안녕 🌏");
    assert.equal(x.call("string_len", "안녕"), 6);
    assert.equal(x.call("concat", "foo", "bar"), "foobar");
  });

  it("long form (> 65535 bytes) in both directions", () => {
    const x = load();
    const big = "x".repeat(70000) + "끝";
    assert.equal(x.call("echo_string", big), big);
    const r = x.call("repeat", "ab", 100000) as string;
    assert.equal(r.length, 200000);
    const bytes = new Uint8Array(300000).map((_, i) => i % 251);
    assert.deepEqual(x.call("echo_bytes", bytes), bytes);
    assert.equal(x.call("bytes_sum", bytes), BigInt(bytes.reduce((a, b) => a + b, 0)));
    assert.equal(x.call("string_len", "가".repeat(30000)), 90000);
  });

  it("bytes accept any ArrayBuffer view", () => {
    const x = load();
    assert.deepEqual(x.call("echo_bytes", new Uint16Array([1, 0x0102])), new Uint8Array([1, 0, 2, 1]));
    assert.deepEqual(x.call("echo_bytes", new Uint8Array(0)), new Uint8Array(0));
  });

  it("lists", () => {
    const x = load();
    assert.deepEqual(x.call("echo_list", ["a", "", "다"]), ["a", "", "다"]);
    assert.deepEqual(x.call("echo_list", []), []);
    assert.equal(x.call("sum_list", [1, 2n, 3, -10]), -4n);
    const r = x.call("range_list", 70000) as number[];
    assert.equal(r.length, 70000);
    assert.equal(r[69999], 69999);
    assertWloopError(() => x.call("sum_list", [1, "two"]), Category.INVALID_ARGUMENT, /list element 1/);
  });

  it("structs (JSON codec ↔ JS objects, others as WloopStruct)", () => {
    const x = load();
    const obj = { name: "wloop", n: [1, 2, { ok: true }] };
    assert.deepEqual(x.call("echo_struct", obj), obj);
    const raw = new WloopStruct(Codec.MSGPACK, new Uint8Array([0x93, 1, 2, 3]));
    const back = x.call("echo_struct", raw) as WloopStruct;
    assert.ok(back instanceof WloopStruct);
    assert.equal(back.codec, Codec.MSGPACK);
    assert.deepEqual(back.data, raw.data);
  });

  it("option", () => {
    const x = load();
    assert.equal(x.call("maybe", 3), "n=3");
    assert.equal(x.call("maybe", -1), undefined);
  });
});

describe("errors", () => {
  it("guest errors become WloopError", () => {
    const x = load();
    assertWloopError(() => x.call("fail", 7, "boom"), Category.GUEST, /^boom$/, 7);
    assertWloopError(() => x.call("fail_code", 9), Category.GUEST, undefined, 9);
    assert.equal(x.call("checked_div", 7, 2), 3);
    assertWloopError(() => x.call("checked_div", 1, 0), Category.GUEST, /division by zero/);
  });

  it("host-side argument errors do not reach the guest", () => {
    const x = load();
    assertWloopError(() => x.call("add", 1), Category.INVALID_ARGUMENT, /takes 2 argument/);
    assertWloopError(() => x.call("no_such_fn"), Category.NOT_FOUND);
    assertWloopError(() => x.call("echo_bytes", Symbol("x") as unknown), Category.INVALID_ARGUMENT);
    assert.equal(x.call("add", 1, 1), 2, "instance still usable");
  });

  it("a panic poisons the instance", () => {
    const x = load();
    assertWloopError(() => x.call("panic_now", "kaboom"), Category.TRAP, /guest panicked: [\s\S]*kaboom/);
    assert.ok(x.poisoned);
    assertWloopError(() => x.call("add", 1, 2), Category.TRAP, /poisoned/);
  });
});

describe("host imports", () => {
  it("borrowed args in, owned results out", () => {
    const x = load();
    assert.equal(x.call("greet_via_host", "wloop"), "hello, wloop");
    assert.equal(x.call("add_via_host", 20, 22), 42);
    assert.deepEqual(x.call("echo_list_via_host", ["a", "b".repeat(70000)]), ["a", "b".repeat(70000)]);
  });

  it("large borrowed buffers round-trip through the host", () => {
    const x = load();
    for (const n of [0, 1, 65535, 65536, 500000]) assert.equal(x.call("echo_bytes_via_host", n), true, `n=${n}`);
  });

  it("host exceptions become Err on the guest side", () => {
    const x = load();
    assert.equal(x.call("fail_via_host", "nope"), "caught HOST: nope");
  });

  it("ERROR detail round-trips in both directions", () => {
    const x = load();
    for (const withMessage of [true, false]) {
      assert.throws(
        () => x.call("fail_with_detail", '{"a":[1,"b"]}', withMessage),
        (e: unknown) => {
          assert.ok(e instanceof WloopError, String(e));
          assert.equal(e.category, Category.GUEST);
          assert.equal(e.code, 7);
          assert.equal(e.wireMessage, withMessage ? "with detail" : undefined);
          assert.deepEqual(e.detail, { a: [1, "b"] }); // a JSON STRUCT decodes to an object
          return true;
        },
      );
    }
    assert.equal(x.call("detail_via_host", '{"b":[1,2]}'), '9:{"b":[1,2]}');
  });

  it("wloop_std provides random bytes and wall-clock time", () => {
    const x = load();
    for (const fn of ["std_random_bytes", "std_getrandom"]) {
      const a = x.call(fn, 70_000) as Uint8Array; // more than one 64 KiB chunk
      const b = x.call(fn, 70_000) as Uint8Array;
      assert.equal(a.length, 70_000, fn);
      assert.notDeepEqual(a, b, fn);
    }
    const ms = Number(x.call("std_unix_time_ms"));
    assert.ok(Math.abs(ms - Date.now()) < 5_000, `${ms}`);
    const secs = Number(x.call("std_system_time_secs"));
    assert.ok(Math.abs(secs - Date.now() / 1000) < 5, `${secs}`);
  });

  it("unchecked host errors trap the guest", () => {
    const x = load();
    assertWloopError(() => x.call("fail_via_host_unchecked", "bad"), Category.TRAP, /app\.fail failed: HOST\(0\): bad/);
  });

  it("logs reach the host logger", () => {
    const x = load();
    logs.length = 0;
    x.call("log_message", 2, "hi from guest");
    x.call("log_message", 4, "오류");
    assert.deepEqual(logs, [
      [2, "hi from guest"],
      [4, "오류"],
    ]);
  });

  it("re-entrant calls from a host function are rejected", () => {
    let inner: unknown;
    const x = Wloop.instantiateSync(module, {
      imports: appImports(undefined, {
        greet: () => {
          try {
            x.call("add", 1, 2);
          } catch (e) {
            inner = e;
          }
          return "ok";
        },
      }),
    });
    assert.equal(x.call("greet_via_host", "a"), "ok");
    assert.ok(inner instanceof WloopError && /re-entrant/.test(inner.message));
  });
});

describe("memory", () => {
  it("guest and host page accounting agree", () => {
    const x = load();
    x.call("echo_string", "x".repeat(200000));
    assertPagesBalanced(x);
  });

  it("does not leak across many calls", () => {
    const x = load();
    const big = "y".repeat(100000);
    const list = Array.from({ length: 100 }, (_, i) => `item-${i}`);
    // record the state after warm-up
    for (let i = 0; i < 3; i++) {
      x.call("echo_string", big);
      x.call("echo_list", list);
      x.call("echo_list_via_host", list);
      assert.throws(() => x.call("fail", 1, "e"));
    }
    const before = allocStats(x);
    for (let i = 0; i < 300; i++) {
      x.call("echo_string", big);
      x.call("echo_list", list);
      x.call("echo_list_via_host", list);
      x.call("echo_i64", 2n ** 62n);
      x.call("echo_f64", 1.25);
      x.call("echo_struct", { i });
      assert.throws(() => x.call("fail", 1, "e"));
      assert.equal(x.call("fail_via_host", "z"), "caught HOST: z");
    }
    const after = allocStats(x);
    assert.equal(after.smallSlots, before.smallSlots, "small slots leaked");
    assert.equal(after.largeRuns, before.largeRuns, "large runs leaked");
    assertPagesBalanced(x);
  });

  it("allocator stress inside the guest", () => {
    const x = load();
    assert.equal(x.call("alloc_stress", 20000, 1, 300000), 0);
    assert.equal(x.call("alloc_stress", 20000, 7, 2000), 0);
    const s = allocStats(x);
    assert.equal(s.largeRuns, 0);
    assertPagesBalanced(x);
    // Freed pages are reused: repeating the same work barely grows memory (5% fragmentation slack)
    const committed = x.stats().committedPages;
    assert.equal(x.call("alloc_stress", 20000, 1, 300000), 0);
    assert.ok(x.stats().committedPages <= committed * 1.05, `${x.stats().committedPages} > ${committed} * 1.05`);
  });

  it("memory grows beyond a single page run on demand", () => {
    const x = load();
    assert.equal(x.call("hold_mib", 64), true);
    const s = x.stats();
    assert.ok(s.allocatedPages >= 1024, `allocated ${s.allocatedPages} pages`);
    assertPagesBalanced(x);
  });

  it("maxPages is enforced and surfaces as allocation failure", () => {
    const x = load(64); // 4 MiB limit
    assert.equal(x.call("hold_mib", 8), false, "try_reserve receives the failure as a value");
    assert.ok(x.stats().failures >= 1);
    assert.equal(x.call("add", 1, 2), 3, "instance still usable after the failure");
    assert.ok(x.stats().committedPages <= 64);
  });

  it("host-side encoding fails with OOM when the guest is full", () => {
    const x = load(32);
    assertWloopError(() => x.call("echo_bytes", new Uint8Array(4 * 1024 * 1024)), Category.OOM);
    assert.equal(x.call("add", 1, 1), 2);
  });
});

function assertWloopError(f: () => unknown, category: number, msg?: RegExp, code?: number) {
  assert.throws(f, (e: unknown) => {
    assert.ok(e instanceof WloopError, `expected WloopError, got ${String(e)}`);
    assert.equal(e.categoryName, new WloopError(category, 0).categoryName);
    if (msg) assert.match(e.message, msg);
    if (code !== undefined) assert.equal(e.code, code);
    return true;
  });
}
