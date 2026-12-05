// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Host page manager (spec/ABI.md 3.2).
package kr.jclab.wloop

/** Memory managed by the page manager. */
interface GrowableMemory {
    /** Current page count. */
    fun pages(): Int

    /** Grows by delta pages. false on failure. */
    fun grow(delta: Int): Boolean
}

/** Page manager statistics. */
data class PageStats(
    /** First page of the managed region (data/stack below it). */
    val basePages: Int,
    val committedPages: Int,
    val allocatedPages: Int,
    val freePages: Int,
    val allocatedRuns: Int,
    /** Fragmentation indicator. */
    val freeRuns: Int,
    val growCount: Int,
    /** If basePages + grownPages ≠ the actual size, someone else grew the memory. */
    val grownPages: Int,
    val highWater: Int,
    val failures: Int,
)

/** Thrown when the Guest breaks the page rules (double free etc.). The Guest is trapped. */
class PageException(message: String) : RuntimeException(message)

/** A contiguous range of pages. */
data class Run(val start: Int, val len: Int)

/** Best-fit page allocator with coalescing. Not thread-safe. */
class PageManager(private val mem: GrowableMemory, maxPages: Int = 16384) {
    val basePage: Int = mem.pages()
    val maxPages: Int = minOf(maxPages, 65536)

    /** Sorted by start ascending; adjacent runs are always merged. */
    private val free = ArrayList<Run>()
    private val allocated = HashMap<Int, Int>()
    private var allocatedPages = 0
    private var growCount = 0
    private var grownPages = 0
    private var highWater = 0
    private var failures = 0

    init {
        require(basePage <= this.maxPages) { "maxPages (${this.maxPages}) is below the module's initial memory ($basePage)" }
    }

    /** Allocates n contiguous pages aligned to a pages and returns the byte address. 0 if there is no space. */
    fun alloc(n: Int, a: Int): Int {
        if (n < 1 || a < 1 || a and (a - 1) != 0) {
            throw PageException("page_alloc: invalid arguments (npages=${n.toUInt()}, align_pages=${a.toUInt()})")
        }
        if (n > 65536 || a > 65536) {
            failures++
            return 0
        }
        val start = takeFromFree(n, a) ?: takeByGrowing(n, a)
        if (start == null) {
            failures++
            return 0
        }
        allocated[start] = n
        allocatedPages += n
        highWater = maxOf(highWater, allocatedPages)
        return start * PAGE_SIZE
    }

    /** Frees a run exactly as it was obtained from [alloc]. */
    fun free(addr: Int, n: Int) {
        val a = addr.toUInt()
        if (a % PAGE_SIZE.toUInt() != 0u) throw PageException("page_free: address $a is not page aligned")
        val start = (a / PAGE_SIZE.toUInt()).toInt()
        val got = allocated[start] ?: throw PageException("page_free: page $start is not the start of an allocated run (double free?)")
        if (got != n) throw PageException("page_free: run at page $start has $got pages, not $n")
        insertFree(start, n)
        allocated.remove(start)
        allocatedPages -= n
    }

    fun stats(): PageStats {
        val committed = mem.pages()
        return PageStats(
            basePages = basePage,
            committedPages = committed,
            allocatedPages = allocatedPages,
            freePages = committed - basePage - allocatedPages,
            allocatedRuns = allocated.size,
            freeRuns = free.size,
            growCount = growCount,
            grownPages = grownPages,
            highWater = highWater,
            failures = failures,
        )
    }

    /** Copy of the free run list (for tests/debugging). */
    fun freeRuns(): List<Run> = free.toList()

    private fun alignUp(v: Long, a: Int): Long = (v + a - 1) / a * a

    // best-fit: the smallest free run that satisfies the constraints.
    private fun takeFromFree(n: Int, a: Int): Int? {
        var best = -1
        for ((i, r) in free.withIndex()) {
            val s = alignUp(r.start.toLong(), a)
            if (s + n <= r.start.toLong() + r.len && (best < 0 || r.len < free[best].len)) best = i
        }
        if (best < 0) return null
        val r = free[best]
        val s = alignUp(r.start.toLong(), a).toInt()
        val pieces = ArrayList<Run>(2)
        if (s > r.start) pieces += Run(r.start, s - r.start)
        val end = r.start + r.len
        if (s + n < end) pieces += Run(s + n, end - (s + n))
        free.removeAt(best)
        free.addAll(best, pieces)
        return s
    }

    // Grow the end of memory. If there is a free run at the end, use it first.
    private fun takeByGrowing(n: Int, a: Int): Int? {
        val cur = mem.pages()
        val last = free.lastOrNull()
        val tail = last != null && last.start + last.len == cur
        val from = if (tail) last!!.start else cur
        val s = alignUp(from.toLong(), a)
        if (s + n > maxPages) return null
        val need = (s + n - cur).toInt()
        if (!mem.grow(need)) return null
        growCount++
        grownPages += need
        if (tail) free.removeAt(free.size - 1)
        if (s > from) insertFree(from, s.toInt() - from)
        return s.toInt()
    }

    private fun insertFree(start: Int, len: Int) {
        var lo = 0
        var hi = free.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (free[mid].start < start) lo = mid + 1 else hi = mid
        }
        val prev = free.getOrNull(lo - 1)
        val next = free.getOrNull(lo)
        if ((prev != null && prev.start + prev.len > start) || (next != null && start + len > next.start)) {
            throw PageException("page_free: run [$start, ${start + len}) overlaps a free run")
        }
        when {
            prev != null && prev.start + prev.len == start -> {
                if (next != null && start + len == next.start) {
                    free[lo - 1] = Run(prev.start, prev.len + len + next.len)
                    free.removeAt(lo)
                } else {
                    free[lo - 1] = Run(prev.start, prev.len + len)
                }
            }
            next != null && start + len == next.start -> free[lo] = Run(start, len + next.len)
            else -> free.add(lo, Run(start, len))
        }
    }
}
