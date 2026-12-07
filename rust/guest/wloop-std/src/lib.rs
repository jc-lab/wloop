// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! Secure random bytes and wall-clock time for wloop guests.
//!
//! `wasm32-unknown-unknown` has neither an entropy source nor a wall clock (`SystemTime::now()` panics there), so
//! this crate gets both from the optional Host module `wloop_std` (spec/ABI.md Appendix D). The Host must provide it,
//! e.g. with `stdImports()` (Node, Kotlin) or `wloop.StdImports()` (Go).
//!
//! ```ignore
//! let key = wloop_std::random_bytes(32)?;
//! let now = wloop_std::system_time();
//! ```
//!
//! ## `getrandom`
//!
//! To make `getrandom` (and so `rand`, `uuid`, ...) use the Host on `wasm32-unknown-unknown`:
//!
//! 1. Add `getrandom = "0.3"` (or `"0.4"`) to your crate's dependencies.
//! 2. Select its custom backend in `.cargo/config.toml`:
//!    ```toml
//!    [target.wasm32-unknown-unknown]
//!    rustflags = ["--cfg", 'getrandom_backend="custom"']
//!    ```
//! 3. Call [`register_getrandom!`] once, in the root crate of the guest module.
//!
//! ## Host module `wloop_std` (spec)
//!
//! | import | Arguments | Result |
//! |---|---|---|
//! | `random_bytes` | `len: U32` (at most 1 MiB) | `BYTES` of `len` cryptographically secure random bytes |
//! | `unix_time_ms` | none | `I64`: milliseconds since the Unix epoch (wall clock, may jump) |

use std::time::{Duration, SystemTime, UNIX_EPOCH};
use wloop::Error;

/// Largest request the Host has to serve in one `random_bytes` call; [`random_fill`] splits larger buffers.
const MAX_CHUNK: usize = 64 * 1024;

#[wloop::import(module = "wloop_std")]
unsafe extern "C" {
    #[link_name = "random_bytes"]
    fn raw_random_bytes(len: u32) -> Result<Vec<u8>, Error>;
    #[link_name = "unix_time_ms"]
    fn raw_unix_time_ms() -> i64;
}

/// Fills `buf` with cryptographically secure random bytes from the Host.
pub fn random_fill(buf: &mut [u8]) -> Result<(), Error> {
    for chunk in buf.chunks_mut(MAX_CHUNK) {
        let bytes = raw_random_bytes(chunk.len() as u32)?;
        if bytes.len() != chunk.len() {
            return Err(Error::new(
                wloop::category::HOST,
                0,
                format!("wloop_std.random_bytes returned {} bytes, expected {}", bytes.len(), chunk.len()),
            ));
        }
        chunk.copy_from_slice(&bytes);
    }
    Ok(())
}

/// `len` cryptographically secure random bytes from the Host.
pub fn random_bytes(len: usize) -> Result<Vec<u8>, Error> {
    let mut buf = vec![0; len];
    random_fill(&mut buf)?;
    Ok(buf)
}

/// Milliseconds since the Unix epoch, from the Host's wall clock. It may jump: measure intervals with the monotonic
/// `wloop::rt::now_ms()` instead.
pub fn unix_time_ms() -> i64 {
    raw_unix_time_ms()
}

/// The Host's wall-clock time as a [`SystemTime`] (`SystemTime::now()` panics on `wasm32-unknown-unknown`).
pub fn system_time() -> SystemTime {
    let ms = unix_time_ms();
    if ms >= 0 {
        UNIX_EPOCH + Duration::from_millis(ms as u64)
    } else {
        UNIX_EPOCH - Duration::from_millis(ms.unsigned_abs())
    }
}

/// Defines getrandom's custom backend (`__getrandom_v03_custom`, used by getrandom 0.3 and 0.4) on top of
/// [`random_fill`], for `wasm32` targets only. Call it once, in the root crate of the guest module: the symbol must be
/// defined exactly once per program, which is why this crate does not define it itself. The calling crate must
/// depend on `getrandom` directly. See the crate documentation for the `--cfg` flag it also needs.
#[macro_export]
macro_rules! register_getrandom {
    () => {
        #[cfg(target_arch = "wasm32")]
        #[unsafe(no_mangle)]
        unsafe extern "Rust" fn __getrandom_v03_custom(
            dest: *mut u8,
            len: usize,
        ) -> ::core::result::Result<(), ::getrandom::Error> {
            // The buffer may be uninitialized: zero it before making a slice of it.
            let buf = unsafe {
                ::core::ptr::write_bytes(dest, 0, len);
                ::core::slice::from_raw_parts_mut(dest, len)
            };
            $crate::random_fill(buf).map_err(|_| ::getrandom::Error::new_custom(0))
        }
    };
}
