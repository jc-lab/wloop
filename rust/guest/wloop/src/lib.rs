// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! wloop guest runtime.
//!
//! - [`Tv`]: 64-bit Tagged Value (spec/ABI.md section 2)
//! - [`alloc`]: pool allocator on top of the Host page manager. Registered automatically as `#[global_allocator]` on wasm32.
//! - [`export`] / [`import`]: macros that export functions over the TV ABI or import Host functions (`async fn` supported)
//! - [`rt`]: single-threaded async runtime (`spawn`, `sleep`, `timeout`, `join_all`)
//!
//! ```ignore
//! #[wloop::export]
//! fn add(a: i32, b: i32) -> i32 { a + b }
//!
//! #[wloop::import(module = "app")]
//! unsafe extern "C" {
//!     fn greet(name: &str) -> String;
//! }
//! ```

pub mod alloc;
mod convert;
mod error;
pub mod log;
pub mod rt;
#[doc(hidden)]
pub mod sys;
pub mod tv;

pub use convert::{free_tv, AsTv, BorrowedTv, FromTv, IntoTv, Struct};
pub use error::Error;
pub use tv::{category, codec, flag, kind, ErrorRecord, Slice, Tv};
pub use wloop_macros::{export, import};

/// The ABI version implemented by this crate.
pub const ABI_VERSION: i32 = 1;

/// Used only by macro-generated code.
#[doc(hidden)]
pub mod __private {
    pub use crate::convert::arg_error;
    use crate::{FromTv, Tv};

    /// Decodes an import return value. Panics on failure (→ trap).
    /// To receive Host errors as values, declare the return type as `Result<T, wloop::Error>`.
    pub fn import_result<R: FromTv>(raw: i64, module: &str, name: &str) -> R {
        match R::from_tv(Tv::from_raw(raw)) {
            Ok(v) => v,
            Err(e) => panic!("wloop import {module}.{name} failed: {e}"),
        }
    }

    /// async import: the call is made immediately (with borrowed arguments), and the result is awaited as a future.
    pub fn import_async<R: FromTv>(
        raw: i64,
        module: &'static str,
        name: &'static str,
    ) -> impl core::future::Future<Output = R> + 'static {
        let call = crate::rt::HostCall::new(Tv::from_raw(raw));
        async move { import_result::<R>(call.await.to_raw(), module, name) }
    }
}
