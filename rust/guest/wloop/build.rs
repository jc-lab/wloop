// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! Decides whether the crate defines the reactor entry `_initialize` (spec/ABI.md Appendix E.1).
//!
//! From rustc 1.100.0, a `cdylib` for a WASI target links wasi-libc's `crt1-reactor.o`, which defines `_initialize`
//! itself; defining it here as well fails to link with "duplicate symbol: _initialize". Older rustc links no reactor
//! object, and wasm32-unknown-unknown never does, so the crate supplies one there (cfg `wloop_own_initialize`).
//! Measured: 1.99.0 does not link `crt1-reactor.o` into a wasm32-wasip1 cdylib, 1.100.0 does.

use std::process::Command;

/// First rustc (major, minor) that links `crt1-reactor.o` into WASI cdylibs.
const CRT_REACTOR_SINCE: (u32, u32) = (1, 100);

fn main() {
    println!("cargo::rustc-check-cfg=cfg(wloop_own_initialize)");
    println!("cargo::rerun-if-env-changed=RUSTC");
    let wasi = std::env::var("CARGO_CFG_TARGET_OS").is_ok_and(|os| os == "wasi");
    if !wasi || rustc_version().is_some_and(|v| v < CRT_REACTOR_SINCE) {
        println!("cargo::rustc-cfg=wloop_own_initialize");
    }
}

/// (major, minor) of the rustc doing the build, from `rustc --version` ("rustc 1.100.1 (hash date)").
fn rustc_version() -> Option<(u32, u32)> {
    let rustc = std::env::var_os("RUSTC").unwrap_or_else(|| "rustc".into());
    let out = Command::new(rustc).arg("--version").output().ok()?;
    let text = String::from_utf8(out.stdout).ok()?;
    let mut parts = text.split_whitespace().nth(1)?.split(['.', '-']);
    Some((parts.next()?.parse().ok()?, parts.next()?.parse().ok()?))
}
