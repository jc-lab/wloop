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
}
