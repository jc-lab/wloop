// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Host page manager (spec/ABI.md 3.2).

import { PAGE } from "./tv.ts";

/** Memory managed by the page manager. */
export interface GrowableMemory {
  /** Current page count. */
  pages(): number;
  /** Grows by `delta` pages. false on failure. */
  grow(delta: number): boolean;
}

export interface PageStats {
  /** First page of the managed region (data/stack below it). */
  basePages: number;
  /** Total pages of current memory. */
  committedPages: number;
  /** Pages allocated to the Guest. */
  allocatedPages: number;
  /** Free pages inside the managed region. */
  freePages: number;
  /** Number of allocated runs. */
  allocatedRuns: number;
  /** Number of free runs (fragmentation indicator). */
  freeRuns: number;
  /** Number of memory.grow calls. */
  growCount: number;
  /** Total pages grown by the page manager. If `basePages + grownPages` differs from the actual memory size, someone else grew the memory. */
  grownPages: number;
  /** Peak value of allocatedPages. */
  highWater: number;
  /** Number of allocation failures (returned 0). */
  failures: number;
}

/** Thrown when the Guest breaks the rules (double free etc.). The Guest is trapped. */
export class PageError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "PageError";
  }
}

interface Run {
  start: number;
  len: number;
}

const isPow2 = (n: number) => Number.isInteger(n) && n > 0 && (n & (n - 1)) === 0;
const alignUp = (v: number, a: number) => Math.ceil(v / a) * a;

export class PageManager {
  readonly basePage: number;
  readonly maxPages: number;
  readonly #mem: GrowableMemory;
  /** Sorted by start ascending; adjacent runs are always merged. */
  readonly #free: Run[] = [];
  readonly #allocated = new Map<number, number>();
  #allocatedPages = 0;
  #growCount = 0;
  #grownPages = 0;
  #highWater = 0;
  #failures = 0;

  constructor(mem: GrowableMemory, options: { maxPages?: number } = {}) {
    this.#mem = mem;
    this.basePage = mem.pages();
    this.maxPages = Math.min(options.maxPages ?? 16384, 65536);
    if (this.basePage > this.maxPages) {
      throw new RangeError(`maxPages (${this.maxPages}) is below the module's initial memory (${this.basePage})`);
    }
  }

  /** Allocates `n` contiguous pages aligned to `a` pages. Returns the byte address, or 0 on failure. */
  alloc(n: number, a: number): number {
    if (!Number.isInteger(n) || n < 1 || !isPow2(a)) {
      throw new PageError(`page_alloc: invalid arguments (npages=${n}, align_pages=${a})`);
    }
    const start = this.#takeFromFree(n, a) ?? this.#takeByGrowing(n, a);
    if (start === undefined) {
      this.#failures++;
      return 0;
    }
    this.#allocated.set(start, n);
    this.#allocatedPages += n;
    this.#highWater = Math.max(this.#highWater, this.#allocatedPages);
    return start * PAGE;
  }

  /** Frees a run exactly as it was obtained from `alloc`. */
  free(addr: number, n: number): void {
    addr = addr >>> 0;
    if (addr % PAGE !== 0) throw new PageError(`page_free: address ${addr} is not page aligned`);
    const start = addr / PAGE;
    const got = this.#allocated.get(start);
    if (got === undefined) throw new PageError(`page_free: page ${start} is not the start of an allocated run (double free?)`);
    if (got !== n) throw new PageError(`page_free: run at page ${start} has ${got} pages, not ${n}`);
    this.#allocated.delete(start);
    this.#allocatedPages -= n;
    this.#insertFree(start, n);
  }

  stats(): PageStats {
    const committed = this.#mem.pages();
    return {
      basePages: this.basePage,
      committedPages: committed,
      allocatedPages: this.#allocatedPages,
      freePages: committed - this.basePage - this.#allocatedPages,
      allocatedRuns: this.#allocated.size,
      freeRuns: this.#free.length,
      growCount: this.#growCount,
      grownPages: this.#grownPages,
      highWater: this.#highWater,
      failures: this.#failures,
    };
  }

  /** Copy of the free run list (for tests/debugging). */
  freeRuns(): Array<{ start: number; len: number }> {
    return this.#free.map((r) => ({ ...r }));
  }

  // best-fit: the smallest free run that satisfies the constraints.
  #takeFromFree(n: number, a: number): number | undefined {
    let best = -1;
    for (let i = 0; i < this.#free.length; i++) {
      const r = this.#free[i];
      const s = alignUp(r.start, a);
      if (s + n <= r.start + r.len && (best < 0 || r.len < this.#free[best].len)) best = i;
    }
    if (best < 0) return undefined;
    const r = this.#free[best];
    const s = alignUp(r.start, a);
    const pieces: Run[] = [];
    if (s > r.start) pieces.push({ start: r.start, len: s - r.start });
    const end = r.start + r.len;
    if (s + n < end) pieces.push({ start: s + n, len: end - (s + n) });
    this.#free.splice(best, 1, ...pieces);
    return s;
  }

  // Grow the end of memory. If there is a free run at the end, use it first.
  #takeByGrowing(n: number, a: number): number | undefined {
    const cur = this.#mem.pages();
    const last = this.#free[this.#free.length - 1];
    const tail = last && last.start + last.len === cur ? last : undefined;
    const from = tail ? tail.start : cur;
    const s = alignUp(from, a);
    const need = s + n - cur;
    if (s + n > this.maxPages || !this.#mem.grow(need)) return undefined;
    this.#growCount++;
    this.#grownPages += need;
    if (tail) this.#free.pop();
    if (s > from) this.#insertFree(from, s - from);
    return s;
  }

  #insertFree(start: number, len: number): void {
    const f = this.#free;
    // find the position by binary search
    let lo = 0;
    let hi = f.length;
    while (lo < hi) {
      const mid = (lo + hi) >> 1;
      if (f[mid].start < start) lo = mid + 1;
      else hi = mid;
    }
    const prev = f[lo - 1];
    const next = f[lo];
    if ((prev && prev.start + prev.len > start) || (next && start + len > next.start)) {
      throw new PageError(`page_free: run [${start}, ${start + len}) overlaps a free run`);
    }
    if (prev && prev.start + prev.len === start) {
      prev.len += len;
      if (next && prev.start + prev.len === next.start) {
        prev.len += next.len;
        f.splice(lo, 1);
      }
    } else if (next && start + len === next.start) {
      next.start = start;
      next.len += len;
    } else {
      f.splice(lo, 0, { start, len });
    }
  }
}
