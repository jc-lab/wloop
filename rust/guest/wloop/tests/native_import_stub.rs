// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// On non-wasm32 targets `#[wloop::import]` generates a stub instead of an undefined extern symbol, so a crate that
// uses imports still links for native `cargo test`; calling the import panics.

#[wloop::import(module = "test_mod")]
unsafe extern "C" {
    fn ping(x: u32) -> u32;
    #[link_name = "fetch"]
    fn test_fetch(url: &str) -> Result<String, wloop::Error>;
}

#[test]
#[should_panic(expected = "wloop import `test_mod.ping` is only available on wasm32 targets")]
fn sync_import_panics_on_native() {
    let _ = ping(1);
}

#[test]
#[should_panic(expected = "wloop import `test_mod.fetch` is only available on wasm32 targets")]
fn renamed_import_panics_on_native() {
    let _ = test_fetch("https://example.com");
}
