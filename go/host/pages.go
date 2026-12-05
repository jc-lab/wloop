// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

import (
	"fmt"
	"sort"
)

// Host page manager (spec/ABI.md 3.2).

// GrowableMemory is the memory managed by the page manager.
type GrowableMemory interface {
	// Pages is the current number of pages.
	Pages() uint32
	// Grow grows by delta pages. Returns false on failure.
	Grow(delta uint32) bool
}

// PageStats holds page manager statistics.
type PageStats struct {
	BasePages      uint32 // first page of the managed region (data/stack below it)
	CommittedPages uint32 // total pages of the current memory
	AllocatedPages uint32 // pages allocated to the Guest
	FreePages      uint32 // free pages inside the managed region
	AllocatedRuns  int
	FreeRuns       int // fragmentation indicator
	GrowCount      int
	GrownPages     uint32 // if BasePages + GrownPages ≠ actual size, someone else grew memory
	HighWater      uint32
	Failures       int
}

// PageError is the error when the Guest breaks page rules (double free, etc.). The Guest is trapped.
type PageError struct{ msg string }

func (e *PageError) Error() string { return e.msg }

// Run is a contiguous range of pages.
type Run struct{ Start, Len uint32 }

// PageManager is a best-fit page allocator with coalescing. It is not safe for concurrent use.
type PageManager struct {
	basePage  uint32
	maxPages  uint32
	mem       GrowableMemory
	free      []Run // ascending by Start; adjacent runs are always coalesced
	allocated map[uint32]uint32
	stats     PageStats
}

// NewPageManager starts managing from the current end of memory. If maxPages is 0, uses 16384 (1 GiB).
func NewPageManager(mem GrowableMemory, maxPages uint32) (*PageManager, error) {
	if maxPages == 0 {
		maxPages = 16384
	}
	maxPages = min(maxPages, 65536)
	base := mem.Pages()
	if base > maxPages {
		return nil, fmt.Errorf("maxPages (%d) is below the module's initial memory (%d)", maxPages, base)
	}
	return &PageManager{basePage: base, maxPages: maxPages, mem: mem, allocated: map[uint32]uint32{}}, nil
}

func alignUp(v, a uint32) uint32 { return (v + a - 1) / a * a }

// Alloc allocates n contiguous pages aligned to a pages and returns the byte address. Returns 0 if there is no space.
func (m *PageManager) Alloc(n, a uint32) (uint32, error) {
	if n < 1 || a == 0 || a&(a-1) != 0 {
		return 0, &PageError{fmt.Sprintf("page_alloc: invalid arguments (npages=%d, align_pages=%d)", n, a)}
	}
	if n > 65536 || a > 65536 {
		m.stats.Failures++
		return 0, nil
	}
	start, ok := m.takeFromFree(n, a)
	if !ok {
		start, ok = m.takeByGrowing(n, a)
	}
	if !ok {
		m.stats.Failures++
		return 0, nil
	}
	m.allocated[start] = n
	m.stats.AllocatedPages += n
	m.stats.HighWater = max(m.stats.HighWater, m.stats.AllocatedPages)
	return start * PageSize, nil
}

// Free returns a run obtained from Alloc, unchanged.
func (m *PageManager) Free(addr, n uint32) error {
	if addr%PageSize != 0 {
		return &PageError{fmt.Sprintf("page_free: address %d is not page aligned", addr)}
	}
	start := addr / PageSize
	got, ok := m.allocated[start]
	if !ok {
		return &PageError{fmt.Sprintf("page_free: page %d is not the start of an allocated run (double free?)", start)}
	}
	if got != n {
		return &PageError{fmt.Sprintf("page_free: run at page %d has %d pages, not %d", start, got, n)}
	}
	if err := m.insertFree(start, n); err != nil {
		return err
	}
	delete(m.allocated, start)
	m.stats.AllocatedPages -= n
	return nil
}

// Stats returns the current statistics.
func (m *PageManager) Stats() PageStats {
	s := m.stats
	s.BasePages = m.basePage
	s.CommittedPages = m.mem.Pages()
	s.FreePages = s.CommittedPages - m.basePage - s.AllocatedPages
	s.AllocatedRuns = len(m.allocated)
	s.FreeRuns = len(m.free)
	return s
}

// FreeRuns returns a copy of the free run list (for tests and debugging).
func (m *PageManager) FreeRuns() []Run { return append([]Run(nil), m.free...) }

// best-fit: the smallest free run that satisfies the request.
func (m *PageManager) takeFromFree(n, a uint32) (uint32, bool) {
	best := -1
	for i, r := range m.free {
		s := alignUp(r.Start, a)
		if uint64(s)+uint64(n) <= uint64(r.Start)+uint64(r.Len) && (best < 0 || r.Len < m.free[best].Len) {
			best = i
		}
	}
	if best < 0 {
		return 0, false
	}
	r := m.free[best]
	s := alignUp(r.Start, a)
	var pieces []Run
	if s > r.Start {
		pieces = append(pieces, Run{r.Start, s - r.Start})
	}
	if end := r.Start + r.Len; s+n < end {
		pieces = append(pieces, Run{s + n, end - (s + n)})
	}
	m.free = append(m.free[:best], append(pieces, m.free[best+1:]...)...)
	return s, true
}

// Extends the end of memory. If a free run sits at the end, it is used first.
func (m *PageManager) takeByGrowing(n, a uint32) (uint32, bool) {
	cur := m.mem.Pages()
	from := cur
	tail := len(m.free) > 0 && m.free[len(m.free)-1].Start+m.free[len(m.free)-1].Len == cur
	if tail {
		from = m.free[len(m.free)-1].Start
	}
	s := uint64(alignUp(from, a))
	if s+uint64(n) > uint64(m.maxPages) {
		return 0, false
	}
	need := uint32(s) + n - cur
	if !m.mem.Grow(need) {
		return 0, false
	}
	m.stats.GrowCount++
	m.stats.GrownPages += need
	if tail {
		m.free = m.free[:len(m.free)-1]
	}
	if uint32(s) > from {
		_ = m.insertFree(from, uint32(s)-from)
	}
	return uint32(s), true
}

func (m *PageManager) insertFree(start, n uint32) error {
	f := m.free
	i := sort.Search(len(f), func(i int) bool { return f[i].Start >= start })
	hasPrev, hasNext := i > 0, i < len(f)
	if (hasPrev && f[i-1].Start+f[i-1].Len > start) || (hasNext && start+n > f[i].Start) {
		return &PageError{fmt.Sprintf("page_free: run [%d, %d) overlaps a free run", start, start+n)}
	}
	switch {
	case hasPrev && f[i-1].Start+f[i-1].Len == start:
		f[i-1].Len += n
		if hasNext && f[i-1].Start+f[i-1].Len == f[i].Start {
			f[i-1].Len += f[i].Len
			m.free = append(f[:i], f[i+1:]...)
		}
	case hasNext && start+n == f[i].Start:
		f[i].Start = start
		f[i].Len += n
	default:
		m.free = append(f[:i], append([]Run{{start, n}}, f[i:]...)...)
	}
	return nil
}
