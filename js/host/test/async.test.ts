// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Async conformance (spec/ABI.md chapter 6). Build first: npm run build:guest

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { before, describe, it } from "node:test";
import { setTimeout as delay } from "node:timers/promises";
import { Category, Wloop, WloopError, type LogLevel } from "../src/index.ts";
import { CONFORMANCE_WASM as WASM, appImports, type Probe as BaseProbe } from "./fixtures.ts";

let module: WebAssembly.Module;

interface Probe extends BaseProbe {
  logs: Array<[LogLevel, string]>;
}

function load(opts: { detectDeadlock?: boolean; pollBudget?: number } = {}): { w: Wloop; probe: Probe } {
  const probe: Probe = { slowCalls: 0, slowAborted: 0, logs: [] };
  const w = Wloop.instantiateSync(module, {
    ...opts,
    log: (l, m) => probe.logs.push([l, m]),
    imports: appImports(probe),
  });
  return { w, probe };
}

/** Whether [live tasks, ready tasks, host waits, outstanding cells] are all 0. */
function assertQuiescent(w: Wloop) {
  assert.deepEqual(w.call("rt_stats"), [0, 0, 0, 0], "guest runtime should be idle");
  assert.deepEqual(w.pending, { guestPromises: 0, hostOps: 0 });
}

async function rejectsWith(p: Promise<unknown>, category: number, msg?: RegExp) {
  await assert.rejects(p, (e: unknown) => {
    assert.ok(e instanceof WloopError, `expected WloopError, got ${String(e)}`);
    assert.equal(e.categoryName, new WloopError(category, 0).categoryName, e.message);
    if (msg) assert.match(e.message, msg);
    return true;
  });
}

before(() => {
  module = new WebAssembly.Module(readFileSync(WASM));
});

describe("async exports", () => {
  it("complete eagerly without a promise when nothing awaits", () => {
    const { w } = load();
    assert.equal(w.call("ready_now", 21), 42, "sync call works for eager completion");
    assertQuiescent(w);
  });

  it("callAsync works for sync exports too", async () => {
    const { w } = load();
    assert.equal(await w.callAsync("add", 1, 2), 3);
  });

  it("sleep then return (timer import)", async () => {
    const { w } = load();
    const t0 = performance.now();
    assert.equal(await w.callAsync("sleep_then", 30, "done"), "done");
    assert.ok(performance.now() - t0 >= 25);
    assertQuiescent(w);
  });

  it("sync call() on a pending async export fails and cleans up", () => {
    const { w } = load();
    assert.throws(() => w.call("sleep_then", 10, "x"), /use callAsync/);
    assertQuiescent(w);
  });

  it("rejections carry guest errors", async () => {
    const { w } = load();
    await rejectsWith(w.callAsync("async_fail", 5, "nope"), Category.GUEST, /^nope$/);
    assertQuiescent(w);
  });

  it("large values cross the async boundary", async () => {
    const { w } = load();
    const data = new Uint8Array(200_000).map((_, i) => i % 256);
    assert.deepEqual(await w.callAsync("async_echo_bytes", 5, data), data);
  });

  it("many concurrent exports on one instance", async () => {
    const { w } = load();
    const results = await Promise.all(Array.from({ length: 200 }, (_, i) => w.callAsync("sleep_then", 1 + (i % 7), `v${i}`)));
    results.forEach((r, i) => assert.equal(r, `v${i}`));
    assertQuiescent(w);
  });
});

describe("async host imports", () => {
  it("host Promise → PROMISE_H → resolved in guest", async () => {
    const { w } = load();
    assert.equal(await w.callAsync("async_add_via_host", 20, 22), 42);
    assertQuiescent(w);
  });

  it("host rejection becomes Err in guest", async () => {
    const { w } = load();
    assert.equal(await w.callAsync("async_fail_via_host", "broken"), "caught HOST: broken");
  });

  it("guest runs host calls concurrently", async () => {
    const { w } = load();
    const elapsed = Number(await w.callAsync("parallel_sleeps", 50, 40));
    assert.ok(elapsed < 40 * 5, `50 sleeps of 40ms took ${elapsed}ms (should overlap)`);
    assert.equal(await w.callAsync("parallel_host_adds", 100), BigInt(2 * ((99 * 100) / 2)));
    assertQuiescent(w);
  });

  it("guest timeout cancels the host operation (AbortSignal)", async () => {
    const { w, probe } = load();
    await rejectsWith(w.callAsync("slow_with_timeout", 1000, 20), Category.TIMEOUT, /timed out after 20 ms/);
    await delay(5);
    assert.equal(probe.slowCalls, 1);
    assert.equal(probe.slowAborted, 1, "host work must be aborted");
    assertQuiescent(w);
    assert.equal(await w.callAsync("slow_with_timeout", 10, 1000), 10);
    assertQuiescent(w);
  });
});

describe("cancellation, deadlock, traps", () => {
  it("AbortSignal on invoke cancels the guest task and its host work", async () => {
    const { w, probe } = load();
    const ac = new AbortController();
    const p = w.invoke("slow_with_timeout", [10_000, 20_000], { signal: ac.signal });
    await delay(10);
    ac.abort(new Error("user gave up"));
    await rejectsWith(p, Category.CANCELLED, /user gave up/);
    await delay(5);
    assert.equal(probe.slowAborted, 1);
    assertQuiescent(w);
  });

  it("AbortSignal.timeout maps to TIMEOUT", async () => {
    const { w } = load();
    // AbortSignal.timeout timers don't keep the event loop alive, so hold it open during the test.
    const keepAlive = setTimeout(() => {}, 10_000);
    try {
      await rejectsWith(w.invoke("wait_never", [], { signal: AbortSignal.timeout(20) }), Category.TIMEOUT);
    } finally {
      clearTimeout(keepAlive);
    }
    assertQuiescent(w);
  });

  it("an already aborted signal never calls the guest", async () => {
    const { w } = load();
    const ac = new AbortController();
    ac.abort();
    await rejectsWith(w.invoke("sleep_then", [1, "x"], { signal: ac.signal }), Category.CANCELLED);
    assertQuiescent(w);
  });

  it("waiting with no pending host work is a DEADLOCK", async () => {
    const { w } = load();
    await rejectsWith(w.callAsync("wait_forever"), Category.DEADLOCK);
    assertQuiescent(w);
  });

  it("deadlock detection can be disabled", async () => {
    const { w } = load({ detectDeadlock: false });
    const ac = new AbortController();
    const p = w.invoke("wait_forever", [], { signal: ac.signal });
    await delay(20);
    assert.equal(w.pending.guestPromises, 1);
    ac.abort();
    await rejectsWith(p, Category.CANCELLED);
    assertQuiescent(w);
  });

  it("a panic in a task rejects everything and poisons the instance", async () => {
    const { w, probe } = load();
    const other = w.callAsync("slow_with_timeout", 10_000, 20_000);
    await rejectsWith(w.callAsync("panic_later", 5), Category.TRAP, /late panic/);
    await rejectsWith(other, Category.TRAP);
    assert.ok(w.poisoned);
    await delay(5);
    assert.equal(probe.slowAborted, 1, "host work is cancelled on trap");
    await rejectsWith(w.callAsync("add", 1, 2), Category.TRAP, /poisoned/);
  });
});

describe("scheduling", () => {
  it("YIELD hands control back to the event loop", async () => {
    const { w } = load({ pollBudget: 4 });
    let ticks = 0;
    const iv = setInterval(() => ticks++, 0);
    try {
      assert.equal(await w.callAsync("yield_many", 2000), 2000);
    } finally {
      clearInterval(iv);
    }
    assert.ok(ticks > 0, "event loop should run between poll batches");
    assertQuiescent(w);
  });

  it("background tasks run after the export returns", async () => {
    const { w, probe } = load();
    w.call("spawn_logger", 10, "from background");
    await delay(40);
    assert.deepEqual(probe.logs, [[2, "from background"]]);
    assertQuiescent(w);
  });

  it("does not leak across many async calls", async () => {
    const { w } = load();
    const stats = () => w.call("alloc_stats") as number[];
    for (let round = 0; round < 3; round++) {
      await Promise.all(Array.from({ length: 50 }, () => w.callAsync("async_add_via_host", 1, 2)));
      await w.callAsync("async_fail_via_host", "x");
      await rejectsWith(w.callAsync("async_fail", 1, "e"), Category.GUEST);
      await w.callAsync("slow_with_timeout", 1000, 1).catch(() => {});
    }
    stats();
    const before = stats();
    for (let round = 0; round < 10; round++) {
      await Promise.all(Array.from({ length: 50 }, () => w.callAsync("async_add_via_host", 1, 2)));
      await w.callAsync("async_fail_via_host", "x");
      await rejectsWith(w.callAsync("async_fail", 1, "e"), Category.GUEST);
      await w.callAsync("slow_with_timeout", 1000, 1).catch(() => {});
    }
    const after = stats();
    assert.equal(after[5], before[5], "small slots leaked");
    assert.equal(after[3], before[3], "large runs leaked");
    assertQuiescent(w);
  });
});
