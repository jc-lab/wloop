// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! Guest object allocator (spec/ABI.md 3.3).
//!
//! - Pages come from a [`PageSource`]. On wasm this is the Host's `wloop.page_alloc` / `wloop.page_free`.
//! - small (class size ≤ 32KiB): 40 size classes. Each class uses spans (1/2/4 pages, aligned to span size)
//!   with a header at the front followed by equal-sized slots. Free slots are linked into an intrusive free list.
//! - large: takes a contiguous page run directly. There is no header; the size is known from the Layout passed at free time.
//! - One empty span is cached per class; the rest are returned to the Host.
//!
//! This allocator is single-threaded only (a wasm instance is single-threaded, spec section 9).

use core::alloc::{GlobalAlloc, Layout};
use core::cell::UnsafeCell;
use core::ptr;

/// Page size (= wasm page).
pub const PAGE: usize = 65536;

/// Maximum class size for small allocations.
pub const MAX_SMALL: usize = 32768;

/// Size class table. Must contain every power of two (16 … 32768) (used for aligned allocation).
pub const CLASS_SIZES: [usize; NUM_CLASSES] = [
    16, 32, 48, 64, 80, 96, 112, 128, //
    160, 192, 224, 256, //
    320, 384, 448, 512, //
    640, 768, 896, 1024, //
    1280, 1536, 1792, 2048, //
    2560, 3072, 3584, 4096, //
    5120, 6144, 7168, 8192, //
    10240, 12288, 14336, 16384, //
    20480, 24576, 28672, 32768,
];
pub const NUM_CLASSES: usize = 40;

const SPAN_MAGIC: u32 = 0x5053_4C57; // "WLSP"

/// Page provider. The Host on wasm, a mock implementation in native tests.
pub trait PageSource {
    /// `npages` contiguous pages, aligned to `align_pages` pages. 0 on failure.
    fn alloc_pages(&self, npages: usize, align_pages: usize) -> usize;
    /// Returns a run obtained from `alloc_pages` as is.
    fn free_pages(&self, addr: usize, npages: usize);
}

#[repr(C)]
struct Span {
    magic: u32,
    class: u8,
    pages: u8,
    in_list: u8,
    _pad: u8,
    cap: u16,
    used: u16,
    /// Offset of the next never-used slot (relative to the span start).
    bump: u32,
    /// Head of the freed-slot list (address, 0 = none). The next address is stored in the usize at the slot start.
    free_head: usize,
    next: *mut Span,
    prev: *mut Span,
}

/// Span header size (16-aligned). 32 bytes on wasm32.
pub const SPAN_HDR: usize = (core::mem::size_of::<Span>() + 15) & !15;

/// Layout info for one size class.
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub struct ClassInfo {
    pub size: usize,
    pub pages: usize,
    /// Offset of the first slot.
    pub first: usize,
    /// Slots per span.
    pub cap: usize,
}

const fn class_info(i: usize) -> ClassInfo {
    let size = CLASS_SIZES[i];
    let pages = if size <= 8192 {
        1
    } else if size <= 16384 {
        2
    } else {
        4
    };
    // Power-of-two classes place slots at offsets that are multiples of the size, guaranteeing align up to size.
    let first = if size.is_power_of_two() {
        let r = if SPAN_HDR > size { SPAN_HDR } else { size };
        r.div_ceil(size) * size
    } else {
        SPAN_HDR
    };
    let cap = (pages * PAGE - first) / size;
    ClassInfo { size, pages, first, cap }
}

/// Layout info for all classes.
pub const CLASSES: [ClassInfo; NUM_CLASSES] = {
    let mut out = [ClassInfo { size: 0, pages: 0, first: 0, cap: 0 }; NUM_CLASSES];
    let mut i = 0;
    while i < NUM_CLASSES {
        out[i] = class_info(i);
        i += 1;
    }
    out
};

/// The small class for `(size, align)`. `None` if large.
#[inline]
pub fn class_index(size: usize, align: usize) -> Option<usize> {
    if align <= 16 {
        let s = size.max(1);
        if s > MAX_SMALL {
            return None;
        }
        if s <= 128 {
            return Some(s.div_ceil(16) - 1);
        }
        Some(CLASS_SIZES.partition_point(|&c| c < s))
    } else {
        let p = size.max(align).checked_next_power_of_two()?;
        if p > MAX_SMALL {
            return None;
        }
        Some(CLASS_SIZES.partition_point(|&c| c < p))
    }
}

#[inline]
fn large_pages(size: usize) -> usize {
    size.div_ceil(PAGE).max(1)
}

/// Allocator statistics.
#[derive(Copy, Clone, Debug, Default, PartialEq, Eq)]
pub struct Stats {
    /// Number of live spans (including cached).
    pub spans: usize,
    /// Number of cached empty spans.
    pub cached_spans: usize,
    /// Pages occupied by spans (including cached).
    pub span_pages: usize,
    /// Number of large runs.
    pub large_runs: usize,
    /// Pages occupied by large runs.
    pub large_pages: usize,
    /// Number of small slots in use.
    pub small_slots: usize,
    /// Number of page requests to the Host.
    pub page_requests: usize,
    /// Number of page returns to the Host.
    pub page_releases: usize,
}

/// The allocator itself. Usable directly in tests, independent of `GlobalAlloc`.
pub struct Heap<S: PageSource> {
    src: S,
    partial: [*mut Span; NUM_CLASSES],
    empty: [*mut Span; NUM_CLASSES],
    stats: Stats,
}

impl<S: PageSource> Heap<S> {
    pub const fn new(src: S) -> Self {
        Heap {
            src,
            partial: [ptr::null_mut(); NUM_CLASSES],
            empty: [ptr::null_mut(); NUM_CLASSES],
            stats: Stats {
                spans: 0,
                cached_spans: 0,
                span_pages: 0,
                large_runs: 0,
                large_pages: 0,
                small_slots: 0,
                page_requests: 0,
                page_releases: 0,
            },
        }
    }

    pub fn stats(&self) -> Stats {
        self.stats
    }

    pub fn source(&self) -> &S {
        &self.src
    }

    /// # Safety
    /// The returned pointer must be passed to [`Heap::dealloc`] with the same `(size, align)`.
    pub unsafe fn alloc(&mut self, size: usize, align: usize) -> *mut u8 {
        if !align.is_power_of_two() {
            return ptr::null_mut();
        }
        unsafe {
            match class_index(size, align) {
                Some(c) => self.alloc_small(c),
                None => self.alloc_large(size, align),
            }
        }
    }

    /// # Safety
    /// `ptr` must be a pointer obtained from this heap with the same `(size, align)`.
    pub unsafe fn dealloc(&mut self, ptr: *mut u8, size: usize, align: usize) {
        if ptr.is_null() {
            return;
        }
        unsafe {
            match class_index(size, align) {
                Some(c) => self.dealloc_small(ptr, c),
                None => self.dealloc_large(ptr, size),
            }
        }
    }

    /// # Safety
    /// Same as [`Heap::dealloc`].
    pub unsafe fn realloc(&mut self, ptr: *mut u8, size: usize, align: usize, new_size: usize) -> *mut u8 {
        let same = match (class_index(size, align), class_index(new_size, align)) {
            (Some(a), Some(b)) => a == b,
            (None, None) => large_pages(size) == large_pages(new_size),
            _ => false,
        };
        if same {
            return ptr;
        }
        unsafe {
            let np = self.alloc(new_size, align);
            if !np.is_null() {
                ptr::copy_nonoverlapping(ptr, np, size.min(new_size));
                self.dealloc(ptr, size, align);
            }
            np
        }
    }

    unsafe fn alloc_large(&mut self, size: usize, align: usize) -> *mut u8 {
        let n = large_pages(size);
        let a = (align / PAGE).max(1);
        let addr = self.src.alloc_pages(n, a);
        self.stats.page_requests += 1;
        if addr == 0 {
            return ptr::null_mut();
        }
        self.stats.large_runs += 1;
        self.stats.large_pages += n;
        addr as *mut u8
    }

    unsafe fn dealloc_large(&mut self, ptr: *mut u8, size: usize) {
        let n = large_pages(size);
        self.src.free_pages(ptr as usize, n);
        self.stats.page_releases += 1;
        self.stats.large_runs -= 1;
        self.stats.large_pages -= n;
    }

    unsafe fn new_span(&mut self, c: usize) -> *mut Span {
        let info = &CLASSES[c];
        let addr = self.src.alloc_pages(info.pages, info.pages);
        self.stats.page_requests += 1;
        if addr == 0 {
            return ptr::null_mut();
        }
        let s = addr as *mut Span;
        unsafe {
            s.write(Span {
                magic: SPAN_MAGIC,
                class: c as u8,
                pages: info.pages as u8,
                in_list: 0,
                _pad: 0,
                cap: info.cap as u16,
                used: 0,
                bump: info.first as u32,
                free_head: 0,
                next: ptr::null_mut(),
                prev: ptr::null_mut(),
            });
        }
        self.stats.spans += 1;
        self.stats.span_pages += info.pages;
        s
    }

    unsafe fn push_partial(&mut self, c: usize, s: *mut Span) {
        unsafe {
            let head = self.partial[c];
            (*s).prev = ptr::null_mut();
            (*s).next = head;
            if !head.is_null() {
                (*head).prev = s;
            }
            (*s).in_list = 1;
        }
        self.partial[c] = s;
    }

    unsafe fn remove_partial(&mut self, c: usize, s: *mut Span) {
        unsafe {
            let (prev, next) = ((*s).prev, (*s).next);
            if prev.is_null() {
                self.partial[c] = next;
            } else {
                (*prev).next = next;
            }
            if !next.is_null() {
                (*next).prev = prev;
            }
            (*s).next = ptr::null_mut();
            (*s).prev = ptr::null_mut();
            (*s).in_list = 0;
        }
    }

    unsafe fn alloc_small(&mut self, c: usize) -> *mut u8 {
        unsafe {
            let mut s = self.partial[c];
            if s.is_null() {
                s = self.empty[c];
                if s.is_null() {
                    s = self.new_span(c);
                    if s.is_null() {
                        return ptr::null_mut();
                    }
                } else {
                    self.empty[c] = ptr::null_mut();
                    self.stats.cached_spans -= 1;
                }
                self.push_partial(c, s);
            }
            let span = &mut *s;
            let slot = if span.free_head != 0 {
                let p = span.free_head;
                span.free_head = (p as *const usize).read();
                p
            } else {
                let p = s as usize + span.bump as usize;
                span.bump += CLASSES[c].size as u32;
                p
            };
            span.used += 1;
            if span.used == span.cap {
                self.remove_partial(c, s);
            }
            self.stats.small_slots += 1;
            slot as *mut u8
        }
    }

    unsafe fn dealloc_small(&mut self, p: *mut u8, c: usize) {
        let info = &CLASSES[c];
        let base = p as usize & !(info.pages * PAGE - 1);
        let s = base as *mut Span;
        unsafe {
            let span = &mut *s;
            if span.magic != SPAN_MAGIC || span.class as usize != c {
                corrupted("dealloc: span header mismatch (wrong size/align or foreign pointer)");
            }
            (p as *mut usize).write(span.free_head);
            span.free_head = p as usize;
            let was_full = span.used == span.cap;
            span.used -= 1;
            self.stats.small_slots -= 1;
            if span.used == 0 {
                if span.in_list != 0 {
                    self.remove_partial(c, s);
                }
                if self.empty[c].is_null() {
                    span.bump = info.first as u32;
                    span.free_head = 0;
                    self.empty[c] = s;
                    self.stats.cached_spans += 1;
                } else {
                    span.magic = 0;
                    self.src.free_pages(base, info.pages);
                    self.stats.page_releases += 1;
                    self.stats.spans -= 1;
                    self.stats.span_pages -= info.pages;
                }
            } else if was_full {
                self.push_partial(c, s);
            }
        }
    }
}

#[cold]
fn corrupted(msg: &str) -> ! {
    panic!("wloop allocator: {msg}");
}

/// Wrapper for `#[global_allocator]`.
pub struct WloopAlloc<S: PageSource> {
    heap: UnsafeCell<Heap<S>>,
}

// A wasm instance is single-threaded (spec section 9).
unsafe impl<S: PageSource> Sync for WloopAlloc<S> {}

impl<S: PageSource> WloopAlloc<S> {
    pub const fn new(src: S) -> Self {
        WloopAlloc { heap: UnsafeCell::new(Heap::new(src)) }
    }

    pub fn stats(&self) -> Stats {
        unsafe { (*self.heap.get()).stats() }
    }
}

unsafe impl<S: PageSource> GlobalAlloc for WloopAlloc<S> {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        unsafe { (*self.heap.get()).alloc(layout.size(), layout.align()) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { (*self.heap.get()).dealloc(ptr, layout.size(), layout.align()) }
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        unsafe { (*self.heap.get()).realloc(ptr, layout.size(), layout.align(), new_size) }
    }
}

// ---------------------------------------------------------------------------
// wasm: Host page manager and global allocator
// ---------------------------------------------------------------------------

/// Host page manager (`wloop.page_alloc` / `wloop.page_free`).
#[derive(Copy, Clone, Default)]
pub struct HostPages;

impl PageSource for HostPages {
    #[inline]
    fn alloc_pages(&self, npages: usize, align_pages: usize) -> usize {
        crate::sys::page_alloc(npages as u32, align_pages as u32) as usize
    }

    #[inline]
    fn free_pages(&self, addr: usize, npages: usize) {
        crate::sys::page_free(addr as u32, npages as u32)
    }
}

#[cfg(target_arch = "wasm32")]
#[global_allocator]
static GLOBAL: WloopAlloc<HostPages> = WloopAlloc::new(HostPages);

/// Global allocator statistics. Default values on non-wasm targets.
pub fn stats() -> Stats {
    #[cfg(target_arch = "wasm32")]
    {
        GLOBAL.stats()
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        Stats::default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;
    use std::collections::{BTreeMap, HashMap};

    /// Emulates pages with the std allocator. Also checks that frees match allocations.
    #[derive(Default)]
    struct MockPages {
        live: RefCell<HashMap<usize, (usize, usize)>>,
        fail: RefCell<bool>,
    }

    impl PageSource for MockPages {
        fn alloc_pages(&self, n: usize, a: usize) -> usize {
            assert!(n >= 1 && a.is_power_of_two());
            if *self.fail.borrow() {
                return 0;
            }
            let layout = std::alloc::Layout::from_size_align(n * PAGE, a * PAGE).unwrap();
            let p = unsafe { std::alloc::alloc(layout) } as usize;
            assert_ne!(p, 0);
            self.live.borrow_mut().insert(p, (n, a));
            p
        }

        fn free_pages(&self, addr: usize, n: usize) {
            let (ln, la) = self.live.borrow_mut().remove(&addr).expect("free of unknown run");
            assert_eq!(ln, n, "page_free size mismatch");
            let layout = std::alloc::Layout::from_size_align(n * PAGE, la * PAGE).unwrap();
            unsafe { std::alloc::dealloc(addr as *mut u8, layout) };
        }
    }

    impl Drop for MockPages {
        fn drop(&mut self) {
            for (p, (n, a)) in self.live.borrow_mut().drain() {
                let layout = std::alloc::Layout::from_size_align(n * PAGE, a * PAGE).unwrap();
                unsafe { std::alloc::dealloc(p as *mut u8, layout) };
            }
        }
    }

    /// Deterministic pseudo-random numbers (xorshift).
    struct Rng(u64);
    impl Rng {
        fn next(&mut self) -> u64 {
            let mut x = self.0;
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            self.0 = x;
            x
        }
        fn below(&mut self, n: u64) -> u64 {
            self.next() % n
        }
    }

    #[test]
    fn class_table_is_sane() {
        assert!(CLASS_SIZES.windows(2).all(|w| w[0] < w[1]));
        assert!(CLASS_SIZES.iter().all(|s| s % 16 == 0));
        let mut p = 16;
        while p <= MAX_SMALL {
            assert!(CLASS_SIZES.contains(&p), "power of two {p} missing");
            p *= 2;
        }
        for c in CLASSES {
            assert!(c.cap >= 1 && c.cap <= u16::MAX as usize, "{c:?}");
            assert!(c.first >= SPAN_HDR);
            assert!(c.first + c.cap * c.size <= c.pages * PAGE, "{c:?}");
            assert_eq!(c.first % 16, 0);
            if c.size.is_power_of_two() {
                assert_eq!(c.first % c.size, 0);
            }
            // internal waste must not exceed 25%
            let used = c.cap * c.size;
            assert!(used * 4 >= c.pages * PAGE * 3, "too much waste: {c:?}");
        }
    }

    #[test]
    fn class_index_is_minimal_and_aligned() {
        let mut align = 1;
        while align <= 65536 {
            for size in (1..=MAX_SMALL + 10).step_by(7).chain([16, 128, 129, 4096, 32768, 32769]) {
                match class_index(size, align) {
                    Some(c) => {
                        let cs = CLASS_SIZES[c];
                        assert!(cs >= size);
                        if align <= 16 {
                            assert!(c == 0 || CLASS_SIZES[c - 1] < size, "not minimal: {size} -> {cs}");
                        } else {
                            assert!(cs.is_power_of_two() && cs >= align);
                        }
                    }
                    None => assert!(size > MAX_SMALL || align > MAX_SMALL || size.max(align).next_power_of_two() > MAX_SMALL),
                }
            }
            align *= 2;
        }
    }

    #[test]
    fn small_slots_are_distinct_and_aligned() {
        let mut h = Heap::new(MockPages::default());
        let mut ptrs = Vec::new();
        for _ in 0..10_000 {
            let p = unsafe { h.alloc(24, 8) };
            assert_eq!(p as usize % 16, 0);
            ptrs.push(p as usize);
        }
        let mut sorted = ptrs.clone();
        sorted.sort();
        sorted.dedup();
        assert_eq!(sorted.len(), ptrs.len());
        for w in sorted.windows(2) {
            assert!(w[1] - w[0] >= 32);
        }
        for p in ptrs {
            unsafe { h.dealloc(p as *mut u8, 24, 8) };
        }
        let st = h.stats();
        assert_eq!(st.small_slots, 0);
        assert_eq!(st.spans, 1, "only 1 empty span is cached");
        assert_eq!(st.cached_spans, 1);
        assert_eq!(h.source().live.borrow().len(), 1);
    }

    #[test]
    fn freed_slots_are_reused() {
        let mut h = Heap::new(MockPages::default());
        let a = unsafe { h.alloc(100, 8) };
        unsafe { h.dealloc(a, 100, 8) };
        let b = unsafe { h.alloc(100, 8) };
        assert_eq!(a, b);
        assert_eq!(h.stats().page_requests, 1);
    }

    #[test]
    fn large_runs_go_straight_to_pages() {
        let mut h = Heap::new(MockPages::default());
        let p = unsafe { h.alloc(200_000, 8) };
        assert_eq!(p as usize % PAGE, 0);
        assert_eq!(h.stats().large_pages, 4);
        unsafe { h.dealloc(p, 200_000, 8) };
        assert_eq!(h.stats().large_pages, 0);
        assert!(h.source().live.borrow().is_empty());
    }

    #[test]
    fn huge_alignment() {
        let mut h = Heap::new(MockPages::default());
        let p = unsafe { h.alloc(10, 1 << 17) };
        assert_eq!(p as usize % (1 << 17), 0);
        unsafe { h.dealloc(p, 10, 1 << 17) };
        assert!(h.source().live.borrow().is_empty());
    }

    #[test]
    fn realloc_in_place_within_class() {
        let mut h = Heap::new(MockPages::default());
        unsafe {
            let p = h.alloc(130, 1);
            p.write_bytes(7, 130);
            assert_eq!(h.realloc(p, 130, 1, 150), p, "130 and 150 share the same 160 class");
            let q = h.realloc(p, 150, 1, 1000);
            assert_ne!(q, p);
            assert!(std::slice::from_raw_parts(q, 130).iter().all(|&b| b == 7));
            h.dealloc(q, 1000, 1);
        }
    }

    #[test]
    fn oom_returns_null() {
        let mut h = Heap::new(MockPages::default());
        *h.source().fail.borrow_mut() = true;
        assert!(unsafe { h.alloc(16, 1) }.is_null());
        assert!(unsafe { h.alloc(1 << 20, 1) }.is_null());
    }

    #[test]
    fn random_stress_no_overlap_no_corruption() {
        let mut h = Heap::new(MockPages::default());
        let mut rng = Rng(0x9E37_79B9_7F4A_7C15);
        // (ptr, size, align, fill byte)
        let mut live: Vec<(usize, usize, usize, u8)> = Vec::new();
        let mut ranges: BTreeMap<usize, usize> = BTreeMap::new();

        for step in 0..60_000u32 {
            let do_alloc = live.is_empty() || rng.below(100) < 55;
            if do_alloc {
                let size = match rng.below(10) {
                    0..=5 => 1 + rng.below(256) as usize,
                    6..=7 => 1 + rng.below(8192) as usize,
                    8 => 1 + rng.below(40_000) as usize,
                    _ => 1 + rng.below(300_000) as usize,
                };
                let align = 1usize << rng.below(8); // 1..128
                let p = unsafe { h.alloc(size, align) } as usize;
                assert_ne!(p, 0);
                assert_eq!(p % align, 0, "misaligned: size={size} align={align}");
                // overlap check
                if let Some((&s, &e)) = ranges.range(..=p).next_back() {
                    assert!(e <= p, "overlap with [{s:#x},{e:#x}) at step {step}");
                }
                if let Some((&s, _)) = ranges.range(p..).next() {
                    assert!(p + size <= s, "overlap at step {step}");
                }
                ranges.insert(p, p + size);
                let fill = (step % 251) as u8;
                unsafe { (p as *mut u8).write_bytes(fill, size) };
                live.push((p, size, align, fill));
            } else {
                let i = rng.below(live.len() as u64) as usize;
                let (p, size, align, fill) = live.swap_remove(i);
                let data = unsafe { std::slice::from_raw_parts(p as *const u8, size) };
                assert!(data.iter().all(|&b| b == fill), "corruption detected at step {step}");
                ranges.remove(&p);
                unsafe { h.dealloc(p as *mut u8, size, align) };
            }
        }
        for (p, size, align, _) in live.drain(..) {
            unsafe { h.dealloc(p as *mut u8, size, align) };
        }
        let st = h.stats();
        assert_eq!(st.small_slots, 0);
        assert_eq!(st.large_runs, 0);
        assert_eq!(st.spans, st.cached_spans, "all remaining spans must be cached");
        assert!(st.cached_spans <= NUM_CLASSES);
        assert_eq!(h.source().live.borrow().len(), st.spans);
    }
}
