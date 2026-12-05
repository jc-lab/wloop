// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { PAGE, PageError, PageManager } from "../src/index.ts";

/** Memory that only simulates the page count. */
function fakeMemory(initial: number, limit = 65536) {
  let pages = initial;
  let grows = 0;
  return {
    pages: () => pages,
    grow: (d: number) => {
      if (pages + d > limit) return false;
      pages += d;
      grows++;
      return true;
    },
    get grows() {
      return grows;
    },
  };
}

const page = (addr: number) => addr / PAGE;

describe("PageManager", () => {
  it("starts managing at the initial memory size", () => {
    const pm = new PageManager(fakeMemory(17));
    assert.equal(pm.basePage, 17);
    assert.equal(page(pm.alloc(1, 1)), 17);
    assert.equal(pm.stats().committedPages, 18);
  });

  it("grows contiguously for multi-page runs", () => {
    const pm = new PageManager(fakeMemory(1));
    const a = pm.alloc(5, 1);
    const b = pm.alloc(3, 1);
    assert.equal(page(a), 1);
    assert.equal(page(b), 6);
    assert.equal(pm.stats().committedPages, 9);
  });

  it("honours alignment and keeps the padding free", () => {
    const pm = new PageManager(fakeMemory(3));
    const a = pm.alloc(4, 4);
    assert.equal(page(a) % 4, 0);
    assert.equal(page(a), 4);
    assert.deepEqual(pm.freeRuns(), [{ start: 3, len: 1 }]);
    // a 1-page request reuses the alignment leftover
    assert.equal(page(pm.alloc(1, 1)), 3);
  });

  it("reuses freed runs with best fit and coalesces neighbours", () => {
    const pm = new PageManager(fakeMemory(0));
    const r = [pm.alloc(2, 1), pm.alloc(1, 1), pm.alloc(4, 1), pm.alloc(1, 1)];
    pm.free(r[0], 2);
    pm.free(r[2], 4);
    // 1 page comes from the 2-page run (best fit)
    assert.equal(pm.alloc(1, 1), r[0]);
    pm.free(r[0], 1);
    pm.free(r[1], 1);
    // [0,2) + [2,3) + [3,7) merged
    assert.deepEqual(pm.freeRuns(), [{ start: 0, len: 7 }]);
    assert.equal(pm.alloc(7, 1), 0 * PAGE);
  });

  it("extends a free tail run instead of growing the full amount", () => {
    const mem = fakeMemory(0);
    const pm = new PageManager(mem);
    const a = pm.alloc(1, 1);
    const b = pm.alloc(2, 1);
    pm.free(b, 2); // 2-page free run at the end
    const c = pm.alloc(5, 1);
    assert.equal(page(c), 1, "should start from the tail run");
    assert.equal(pm.stats().committedPages, 6, "should grow by only 3 pages");
    pm.free(a, 1);
    pm.free(c, 5);
    assert.deepEqual(pm.freeRuns(), [{ start: 0, len: 6 }]);
  });

  it("returns 0 when maxPages would be exceeded", () => {
    const pm = new PageManager(fakeMemory(2), { maxPages: 10 });
    assert.notEqual(pm.alloc(8, 1), 0);
    assert.equal(pm.alloc(1, 1), 0);
    assert.equal(pm.stats().failures, 1);
  });

  it("returns 0 when the memory refuses to grow", () => {
    const pm = new PageManager(fakeMemory(2, 4));
    assert.equal(pm.alloc(3, 1), 0);
    assert.notEqual(pm.alloc(2, 1), 0);
  });

  it("rejects protocol violations", () => {
    const pm = new PageManager(fakeMemory(1));
    const a = pm.alloc(2, 1);
    assert.throws(() => pm.free(a + 1, 2), PageError);
    assert.throws(() => pm.free(a, 1), PageError, "partial free");
    assert.throws(() => pm.free(a + PAGE, 1), PageError, "not a run start");
    pm.free(a, 2);
    assert.throws(() => pm.free(a, 2), PageError, "double free");
    assert.throws(() => pm.alloc(0, 1), PageError);
    assert.throws(() => pm.alloc(1, 3), PageError);
  });

  it("tracks statistics", () => {
    const pm = new PageManager(fakeMemory(4));
    const a = pm.alloc(3, 1);
    pm.alloc(1, 1);
    pm.free(a, 3);
    const s = pm.stats();
    assert.equal(s.basePages, 4);
    assert.equal(s.allocatedPages, 1);
    assert.equal(s.freePages, 3);
    assert.equal(s.highWater, 4);
    assert.equal(s.allocatedRuns, 1);
    assert.equal(s.freeRuns, 1);
  });

  it("survives a randomized workload without overlap", () => {
    const pm = new PageManager(fakeMemory(0), { maxPages: 65536 });
    let seed = 12345;
    const rnd = (n: number) => ((seed = (seed * 1103515245 + 12345) >>> 0) % n);
    const live = new Map<number, number>();
    for (let i = 0; i < 20000; i++) {
      if (live.size === 0 || rnd(100) < 55) {
        const n = 1 + rnd(8);
        const a = 1 << rnd(3);
        const p = page(pm.alloc(n, a));
        assert.equal(p % a, 0);
        for (const [s, len] of live) assert.ok(p + n <= s || s + len <= p, "overlap");
        live.set(p, n);
      } else {
        const keys = [...live.keys()];
        const s = keys[rnd(keys.length)];
        pm.free(s * PAGE, live.get(s)!);
        live.delete(s);
      }
    }
    for (const [s, n] of live) pm.free(s * PAGE, n);
    const st = pm.stats();
    assert.equal(st.allocatedPages, 0);
    assert.equal(st.freeRuns, 1, "freeing everything merges into a single run");
  });
});
