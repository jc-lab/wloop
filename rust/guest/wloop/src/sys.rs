// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! Host imports (module `wloop`) and core exports (spec/ABI.md sections 4 and 7).

#[cfg(target_arch = "wasm32")]
mod imp {
    #[link(wasm_import_module = "wloop")]
    unsafe extern "C" {
        #[link_name = "page_alloc"]
        pub fn page_alloc(npages: i32, align_pages: i32) -> i32;
        #[link_name = "page_free"]
        pub fn page_free(addr: i32, npages: i32);
        #[link_name = "log"]
        pub fn log(level: i32, msg: i64);
        #[link_name = "abort"]
        pub fn abort(msg: i64);
        #[link_name = "promise_settled"]
        pub fn promise_settled(promise: i64);
        #[link_name = "cancel"]
        pub fn cancel(promise: i64);
        #[link_name = "timer"]
        pub fn timer(ms: i32) -> i64;
        #[link_name = "now"]
        pub fn now() -> i64;
    }
}

/// `wloop.promise_settled` (spec 6.2).
#[inline]
pub fn promise_settled(promise: crate::Tv) {
    #[cfg(target_arch = "wasm32")]
    unsafe {
        imp::promise_settled(promise.to_raw())
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        let _ = promise;
    }
}

/// `wloop.cancel` (spec 6.3).
#[inline]
pub fn cancel(promise: crate::Tv) {
    #[cfg(target_arch = "wasm32")]
    unsafe {
        imp::cancel(promise.to_raw())
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        let _ = promise;
    }
}

/// `wloop.timer`: PROMISE_H that resolves to UNIT after `ms`.
#[inline]
pub fn timer(ms: u32) -> crate::Tv {
    #[cfg(target_arch = "wasm32")]
    unsafe {
        crate::Tv::from_raw(imp::timer(ms as i32))
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        let _ = ms;
        crate::Tv::UNIT
    }
}

/// `wloop.now`: Host monotonic clock (ms, raw i64).
#[inline]
pub fn now() -> i64 {
    #[cfg(target_arch = "wasm32")]
    unsafe {
        imp::now()
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        0
    }
}

/// `wloop.page_alloc`. 0 on failure.
#[inline]
pub fn page_alloc(npages: u32, align_pages: u32) -> u32 {
    #[cfg(target_arch = "wasm32")]
    unsafe {
        imp::page_alloc(npages as i32, align_pages as i32) as u32
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        let _ = (npages, align_pages);
        0
    }
}

/// `wloop.page_free`.
#[inline]
pub fn page_free(addr: u32, npages: u32) {
    #[cfg(target_arch = "wasm32")]
    unsafe {
        imp::page_free(addr as i32, npages as i32)
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        let _ = (addr, npages);
    }
}

/// `wloop.log`. `msg` is a borrowed STRING TV.
#[inline]
pub fn log(level: i32, msg: crate::Tv) {
    #[cfg(target_arch = "wasm32")]
    unsafe {
        imp::log(level, msg.to_raw())
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        let _ = (level, msg);
    }
}

/// `wloop.abort`. `msg` is a borrowed STRING TV.
#[inline]
pub fn abort(msg: crate::Tv) {
    #[cfg(target_arch = "wasm32")]
    unsafe {
        imp::abort(msg.to_raw())
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        let _ = msg;
    }
}

#[cfg(target_arch = "wasm32")]
mod exports {
    use crate::{AsTv, Tv};
    use std::alloc::Layout;

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_abi_version() -> i32 {
        crate::ABI_VERSION
    }

    /// Reactor entry (spec/ABI.md 4.1, Appendix E): runs the static constructors (wasi-libc's and any linked C/C++
    /// code's) once. Hosts call it before `wloop_abi_version`.
    ///
    /// Without an `_initialize` export, wasm-ld treats a module that has constructors as a command and wraps every
    /// export with `__wasm_call_ctors`, re-running them on each call. rustc 1.100+ links wasi-libc's `crt1-reactor.o`
    /// into WASI cdylibs, which defines `_initialize`; elsewhere (wasm32-unknown-unknown, or older rustc) this
    /// definition takes its place (see build.rs), so every wloop guest is a proper reactor whatever C code it links.
    /// It mirrors `crt1-reactor.o`, which also traps when called twice.
    #[cfg(wloop_own_initialize)]
    #[unsafe(no_mangle)]
    pub extern "C" fn _initialize() {
        unsafe extern "C" {
            fn __wasm_call_ctors();
        }
        static mut DONE: bool = false;
        // single-threaded (spec section 9)
        unsafe {
            if DONE {
                core::arch::wasm32::unreachable();
            }
            DONE = true;
            __wasm_call_ctors();
        }
    }

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_init() -> i64 {
        static mut DONE: bool = false;
        // single-threaded (spec section 9)
        unsafe {
            if DONE {
                return Tv::UNIT.to_raw();
            }
            DONE = true;
        }
        std::panic::set_hook(Box::new(|info| {
            let msg = info.to_string();
            super::abort(msg.as_str().as_tv().tv());
        }));
        Tv::UNIT.to_raw()
    }

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_alloc(size: i32, align: i32) -> i32 {
        let (size, align) = (size as u32 as usize, align as u32 as usize);
        if !align.is_power_of_two() {
            return 0;
        }
        if size == 0 {
            return align as i32;
        }
        match Layout::from_size_align(size, align) {
            Ok(l) => unsafe { std::alloc::alloc(l) as usize as i32 },
            Err(_) => 0,
        }
    }

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_free(ptr: i32, size: i32, align: i32) {
        let (ptr, size, align) = (ptr as u32 as usize, size as u32 as usize, align as u32 as usize);
        if ptr == 0 || size == 0 || !align.is_power_of_two() {
            return;
        }
        unsafe { std::alloc::dealloc(ptr as *mut u8, Layout::from_size_align_unchecked(size, align)) }
    }

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_free_tv(tv: i64) {
        crate::free_tv(Tv::from_raw(tv))
    }

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_poll(budget: i32) -> i32 {
        crate::rt::poll(budget.max(1) as u32)
    }

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_resolve(promise: i64, result: i64) {
        crate::rt::resolve(Tv::from_raw(promise), Tv::from_raw(result))
    }

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_resolve_batch(ptr: i32, n: i32) {
        let (p, n) = (ptr as u32 as usize, n as u32 as usize);
        if p == 0 || n == 0 {
            return;
        }
        // read everything first, free the array, then resolve (allocation may happen during resolve).
        let entries: Vec<(u64, u64)> =
            (0..n).map(|i| unsafe { ((p as *const u64).add(2 * i).read(), (p as *const u64).add(2 * i + 1).read()) }).collect();
        unsafe { std::alloc::dealloc(p as *mut u8, Layout::from_size_align_unchecked(n * 16, 8)) };
        for (promise, result) in entries {
            crate::rt::resolve(Tv(promise), Tv(result));
        }
    }

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_cancel(promise: i64) {
        crate::rt::cancel(Tv::from_raw(promise))
    }

    #[unsafe(no_mangle)]
    pub extern "C" fn wloop_promise_release(promise: i64) {
        crate::rt::release(Tv::from_raw(promise))
    }
}
