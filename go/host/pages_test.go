// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop_test

import (
	"errors"
	"testing"

	wloop "github.com/jc-lab/wloop/go/host"
)

// fakeMemory only simulates the page count.
type fakeMemory struct{ pages, limit uint32 }

func (m *fakeMemory) Pages() uint32 { return m.pages }
func (m *fakeMemory) Grow(d uint32) bool {
	if m.pages+d > m.limit {
		return false
	}
	m.pages += d
	return true
}

func newPM(t *testing.T, initial, limit, maxPages uint32) *wloop.PageManager {
	t.Helper()
	if limit == 0 {
		limit = 65536
	}
	pm, err := wloop.NewPageManager(&fakeMemory{initial, limit}, maxPages)
	if err != nil {
		t.Fatal(err)
	}
	return pm
}

func mustAlloc(t *testing.T, pm *wloop.PageManager, n, a uint32) uint32 {
	t.Helper()
	addr, err := pm.Alloc(n, a)
	if err != nil {
		t.Fatal(err)
	}
	return addr
}

func mustFree(t *testing.T, pm *wloop.PageManager, addr, n uint32) {
	t.Helper()
	if err := pm.Free(addr, n); err != nil {
		t.Fatal(err)
	}
}

func pg(addr uint32) uint32 { return addr / wloop.PageSize }

func TestPageManager(t *testing.T) {
	t.Run("starts managing at the initial memory size", func(t *testing.T) {
		pm := newPM(t, 17, 0, 0)
		eq(t, pg(mustAlloc(t, pm, 1, 1)), uint32(17))
		eq(t, pm.Stats().CommittedPages, uint32(18))
	})

	t.Run("grows contiguously for multi-page runs", func(t *testing.T) {
		pm := newPM(t, 1, 0, 0)
		eq(t, pg(mustAlloc(t, pm, 5, 1)), uint32(1))
		eq(t, pg(mustAlloc(t, pm, 3, 1)), uint32(6))
		eq(t, pm.Stats().CommittedPages, uint32(9))
	})

	t.Run("honours alignment and keeps the padding free", func(t *testing.T) {
		pm := newPM(t, 3, 0, 0)
		eq(t, pg(mustAlloc(t, pm, 4, 4)), uint32(4))
		eq(t, pm.FreeRuns(), []wloop.Run{{Start: 3, Len: 1}})
		eq(t, pg(mustAlloc(t, pm, 1, 1)), uint32(3), "padding is reused")
	})

	t.Run("reuses freed runs with best fit and coalesces neighbours", func(t *testing.T) {
		pm := newPM(t, 0, 0, 0)
		r := []uint32{mustAlloc(t, pm, 2, 1), mustAlloc(t, pm, 1, 1), mustAlloc(t, pm, 4, 1), mustAlloc(t, pm, 1, 1)}
		mustFree(t, pm, r[0], 2)
		mustFree(t, pm, r[2], 4)
		eq(t, mustAlloc(t, pm, 1, 1), r[0], "best fit")
		mustFree(t, pm, r[0], 1)
		mustFree(t, pm, r[1], 1)
		eq(t, pm.FreeRuns(), []wloop.Run{{Start: 0, Len: 7}})
		eq(t, mustAlloc(t, pm, 7, 1), uint32(0))
	})

	t.Run("extends a free tail run instead of growing the full amount", func(t *testing.T) {
		pm := newPM(t, 0, 0, 0)
		a := mustAlloc(t, pm, 1, 1)
		b := mustAlloc(t, pm, 2, 1)
		mustFree(t, pm, b, 2)
		c := mustAlloc(t, pm, 5, 1)
		eq(t, pg(c), uint32(1))
		eq(t, pm.Stats().CommittedPages, uint32(6))
		mustFree(t, pm, a, 1)
		mustFree(t, pm, c, 5)
		eq(t, pm.FreeRuns(), []wloop.Run{{Start: 0, Len: 6}})
	})

	t.Run("returns 0 when maxPages would be exceeded", func(t *testing.T) {
		pm := newPM(t, 2, 0, 10)
		ok(t, mustAlloc(t, pm, 8, 1) != 0)
		eq(t, mustAlloc(t, pm, 1, 1), uint32(0))
		eq(t, pm.Stats().Failures, 1)
	})

	t.Run("returns 0 when the memory refuses to grow", func(t *testing.T) {
		pm := newPM(t, 2, 4, 0)
		eq(t, mustAlloc(t, pm, 3, 1), uint32(0))
		ok(t, mustAlloc(t, pm, 2, 1) != 0)
	})

	t.Run("rejects protocol violations", func(t *testing.T) {
		pm := newPM(t, 1, 0, 0)
		a := mustAlloc(t, pm, 2, 1)
		var pe *wloop.PageError
		ok(t, errors.As(pm.Free(a+1, 2), &pe), "unaligned")
		ok(t, errors.As(pm.Free(a, 1), &pe), "partial free")
		ok(t, errors.As(pm.Free(a+wloop.PageSize, 1), &pe), "not a run start")
		mustFree(t, pm, a, 2)
		ok(t, errors.As(pm.Free(a, 2), &pe), "double free")
		_, err := pm.Alloc(0, 1)
		ok(t, errors.As(err, &pe))
		_, err = pm.Alloc(1, 3)
		ok(t, errors.As(err, &pe))
	})

	t.Run("tracks statistics", func(t *testing.T) {
		pm := newPM(t, 4, 0, 0)
		a := mustAlloc(t, pm, 3, 1)
		mustAlloc(t, pm, 1, 1)
		mustFree(t, pm, a, 3)
		s := pm.Stats()
		eq(t, [6]uint32{s.BasePages, s.AllocatedPages, s.FreePages, s.HighWater, uint32(s.AllocatedRuns), uint32(s.FreeRuns)},
			[6]uint32{4, 1, 3, 4, 1, 1})
	})

	t.Run("survives a randomized workload without overlap", func(t *testing.T) {
		pm := newPM(t, 0, 0, 65536)
		seed := uint32(12345)
		rnd := func(n uint32) uint32 { seed = seed*1103515245 + 12345; return seed % n }
		live := map[uint32]uint32{}
		for range 20000 {
			if len(live) == 0 || rnd(100) < 55 {
				n, a := 1+rnd(8), uint32(1)<<rnd(3)
				p := pg(mustAlloc(t, pm, n, a))
				ok(t, p%a == 0)
				for s, l := range live {
					ok(t, p+n <= s || s+l <= p, "overlap")
				}
				live[p] = n
			} else {
				k := rnd(uint32(len(live)))
				for s, n := range live {
					if k == 0 {
						mustFree(t, pm, s*wloop.PageSize, n)
						delete(live, s)
						break
					}
					k--
				}
			}
		}
		for s, n := range live {
			mustFree(t, pm, s*wloop.PageSize, n)
		}
		eq(t, pm.Stats().AllocatedPages, uint32(0))
		eq(t, pm.Stats().FreeRuns, 1)
	})
}
