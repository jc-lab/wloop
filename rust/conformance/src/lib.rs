// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! wloop conformance guest.
//!
//! A set of test exports for which every Host implementation must produce the same results.
//! Host tests must provide the following imports in the `app` module:
//!
//! | import | Behavior |
//! |---|---|
//! | `app.greet(name: STRING) -> STRING` | `"hello, " + name` |
//! | `app.add(a: I32, b: I32) -> I32` | `a + b` |
//! | `app.fail(msg: STRING) -> ERROR` | throws an error with `msg` as the message |
//! | `app.fail_detail(json: STRING) -> ERROR` | throws a HOST error with code 9 whose detail is a JSON STRUCT holding `json` as is |
//! | `app.echo(v: any) -> any` | returns the received value as is (copies the borrowed value and returns it OWNED) |
//! | `app.add_async(a: I32, b: I32) -> PROMISE_H(I32)` | `a + b`, asynchronously |
//! | `app.fail_async(msg: STRING) -> PROMISE_H(ERROR)` | fails asynchronously |
//! | `app.slow(ms: U32) -> PROMISE_H(U32)` | completes with `ms` after `ms`. Counts cancellations if cancelled |
//! | `app.never() -> PROMISE_H` | never completes |
//!
//! It also imports the optional Host module `wloop_std` (spec Appendix D), so the Host must provide that as well.

use wloop::{Error, Struct, Tv};

// ---------------------------------------------------------------------------
// Scalars
// ---------------------------------------------------------------------------

#[wloop::export]
fn add(a: i32, b: i32) -> i32 {
    a.wrapping_add(b)
}

#[wloop::export]
fn echo_bool(v: bool) -> bool {
    v
}

#[wloop::export]
fn echo_i32(v: i32) -> i32 {
    v
}

#[wloop::export]
fn echo_u32(v: u32) -> u32 {
    v
}

#[wloop::export]
fn echo_f32(v: f32) -> f32 {
    v
}

#[wloop::export]
fn echo_char(v: char) -> char {
    v
}

#[wloop::export]
fn echo_i64(v: i64) -> i64 {
    v
}

#[wloop::export]
fn echo_u64(v: u64) -> u64 {
    v
}

#[wloop::export]
fn echo_f64(v: f64) -> f64 {
    v
}

#[wloop::export]
fn nothing() {}

#[wloop::export]
#[allow(clippy::too_many_arguments)]
fn sum16(
    a0: i32, a1: i32, a2: i32, a3: i32, a4: i32, a5: i32, a6: i32, a7: i32,
    a8: i32, a9: i32, a10: i32, a11: i32, a12: i32, a13: i32, a14: i32, a15: i32,
) -> i32 {
    [a0, a1, a2, a3, a4, a5, a6, a7, a8, a9, a10, a11, a12, a13, a14, a15].iter().sum()
}

/// Returns the kind of the original TV as is (to check Host encoding).
#[wloop::export]
fn kind_of(v: Tv) -> u32 {
    let k = v.kind() as u32;
    wloop::free_tv(v);
    k
}

// ---------------------------------------------------------------------------
// Variable-length data
// ---------------------------------------------------------------------------

#[wloop::export]
fn echo_string(s: String) -> String {
    s
}

#[wloop::export]
fn echo_bytes(b: Vec<u8>) -> Vec<u8> {
    b
}

#[wloop::export]
fn string_len(s: String) -> u32 {
    s.len() as u32
}

#[wloop::export]
fn concat(a: String, b: String) -> String {
    a + &b
}

#[wloop::export]
fn repeat(s: String, n: u32) -> String {
    s.repeat(n as usize)
}

#[wloop::export]
fn bytes_sum(b: Vec<u8>) -> u64 {
    b.iter().map(|&x| x as u64).sum()
}

#[wloop::export]
fn echo_list(v: Vec<String>) -> Vec<String> {
    v
}

#[wloop::export]
fn sum_list(v: Vec<i64>) -> i64 {
    v.iter().sum()
}

#[wloop::export]
fn range_list(n: u32) -> Vec<u32> {
    (0..n).collect()
}

#[wloop::export]
fn echo_struct(s: Struct) -> Struct {
    s
}

#[wloop::export]
fn maybe(n: i32) -> Option<String> {
    (n >= 0).then(|| format!("n={n}"))
}

// ---------------------------------------------------------------------------
// Errors
// ---------------------------------------------------------------------------

#[wloop::export]
fn fail(code: u32, msg: String) -> Result<(), Error> {
    Err(Error::guest(code, msg))
}

#[wloop::export]
fn fail_code(code: u32) -> Result<(), Error> {
    Err(Error::code_only(wloop::category::GUEST, code))
}

#[wloop::export]
fn checked_div(a: i32, b: i32) -> Result<i32, String> {
    if b == 0 { Err("division by zero".into()) } else { Ok(a / b) }
}

#[wloop::export]
fn panic_now(msg: String) {
    panic!("{msg}");
}

// ---------------------------------------------------------------------------
// Host import
// ---------------------------------------------------------------------------

#[wloop::import(module = "app")]
unsafe extern "C" {
    fn greet(name: &str) -> String;
    #[link_name = "add"]
    fn host_add(a: i32, b: i32) -> i32;
    #[link_name = "fail"]
    fn host_fail(msg: &str) -> Result<String, Error>;
    #[link_name = "echo"]
    fn host_echo_list(v: &[String]) -> Vec<String>;
    #[link_name = "echo"]
    fn host_echo_bytes(v: &[u8]) -> Vec<u8>;
}

#[wloop::export]
fn greet_via_host(name: String) -> String {
    greet(&name)
}

#[wloop::export]
fn add_via_host(a: i32, b: i32) -> i32 {
    host_add(a, b)
}

#[wloop::export]
fn fail_via_host(msg: String) -> String {
    match host_fail(&msg) {
        Ok(s) => format!("unexpected ok: {s}"),
        Err(e) => format!("caught {}: {}", e.category_name(), e.message.unwrap_or_default()),
    }
}

// ---------------------------------------------------------------------------
// ERROR detail
// ---------------------------------------------------------------------------

/// Fails with GUEST code 7 carrying `json` as a JSON STRUCT detail (with or without a message).
#[wloop::export]
fn fail_with_detail(json: String, with_message: bool) -> Result<(), Error> {
    let e = if with_message { Error::guest(7, "with detail") } else { Error::code_only(wloop::category::GUEST, 7) };
    Err(e.with_json_detail(json))
}

#[wloop::import(module = "app")]
unsafe extern "C" {
    #[link_name = "fail_detail"]
    fn host_fail_detail(json: &str) -> Result<(), Error>;
}

/// Receives the Host error from `app.fail_detail` and returns `"<code>:<detail JSON>"`.
#[wloop::export]
fn detail_via_host(json: String) -> String {
    match host_fail_detail(&json) {
        Ok(()) => "unexpected ok".into(),
        Err(e) => format!("{}:{}", e.code, e.detail.as_ref().and_then(|d| d.as_json()).unwrap_or("-")),
    }
}

/// Must trap if the Host error is not received as a `Result`.
#[wloop::export]
fn fail_via_host_unchecked(msg: String) -> String {
    greet_unchecked_fail(&msg)
}

#[wloop::import(module = "app")]
unsafe extern "C" {
    #[link_name = "fail"]
    fn greet_unchecked_fail(msg: &str) -> String;
}

#[wloop::export]
fn echo_list_via_host(v: Vec<String>) -> Vec<String> {
    host_echo_list(&v)
}

/// Round-trips `n` bytes through the Host and checks the content is unchanged (including the long form).
#[wloop::export]
fn echo_bytes_via_host(n: u32) -> bool {
    let data: Vec<u8> = (0..n).map(|i| (i * 7 + 3) as u8).collect();
    host_echo_bytes(&data) == data
}

#[wloop::export]
fn log_message(level: u32, msg: String) {
    let lvl = match level {
        0 => wloop::log::Level::Trace,
        1 => wloop::log::Level::Debug,
        2 => wloop::log::Level::Info,
        3 => wloop::log::Level::Warn,
        _ => wloop::log::Level::Error,
    };
    wloop::log::log(lvl, &msg);
}

// ---------------------------------------------------------------------------
// Memory
// ---------------------------------------------------------------------------

/// `[spans, cached_spans, span_pages, large_runs, large_pages, small_slots, page_requests, page_releases]`
#[wloop::export]
fn alloc_stats() -> Vec<u32> {
    let s = wloop::alloc::stats();
    [s.spans, s.cached_spans, s.span_pages, s.large_runs, s.large_pages, s.small_slots, s.page_requests, s.page_releases]
        .iter()
        .map(|&v| v as u32)
        .collect()
}

/// Repeats alloc/free with random sizes and alignments, checking for content corruption and alignment. Returns the number of problems (0 means OK).
#[wloop::export]
fn alloc_stress(rounds: u32, seed: u32, max_size: u32) -> u32 {
    use std::alloc::{alloc, dealloc, Layout};
    let mut x = (seed as u64) | 1;
    let mut rnd = move || {
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        x
    };
    let mut live: Vec<(*mut u8, Layout, u8)> = Vec::new();
    let mut errors = 0u32;
    for step in 0..rounds {
        if live.is_empty() || rnd() % 100 < 55 {
            let size = 1 + (rnd() % max_size.max(1) as u64) as usize;
            let size = if rnd() % 4 == 0 { size } else { size % 512 + 1 };
            let align = 1usize << (rnd() % 8);
            let layout = Layout::from_size_align(size, align).unwrap();
            let p = unsafe { alloc(layout) };
            if p.is_null() || !(p as usize).is_multiple_of(align) {
                errors += 1;
                continue;
            }
            let fill = (step % 251) as u8;
            unsafe { p.write_bytes(fill, size) };
            live.push((p, layout, fill));
        } else {
            let i = (rnd() % live.len() as u64) as usize;
            let (p, layout, fill) = live.swap_remove(i);
            let ok = unsafe { std::slice::from_raw_parts(p, layout.size()) }.iter().all(|&b| b == fill);
            if !ok {
                errors += 1;
            }
            unsafe { dealloc(p, layout) };
        }
    }
    for (p, layout, fill) in live {
        if !unsafe { std::slice::from_raw_parts(p, layout.size()) }.iter().all(|&b| b == fill) {
            errors += 1;
        }
        unsafe { dealloc(p, layout) };
    }
    errors
}

/// Allocates and holds `mib` MiB (OOM test). Returns true on success.
#[wloop::export]
fn hold_mib(mib: u32) -> bool {
    let mut v: Vec<u8> = Vec::new();
    if v.try_reserve_exact(mib as usize * 1024 * 1024).is_err() {
        return false;
    }
    v.resize(mib as usize * 1024 * 1024, 1);
    std::mem::forget(v);
    true
}

// ---------------------------------------------------------------------------
// Async (spec section 6)
// ---------------------------------------------------------------------------

use wloop::rt;

#[wloop::import(module = "app")]
unsafe extern "C" {
    async fn add_async(a: i32, b: i32) -> i32;
    async fn fail_async(msg: &str) -> Result<String, Error>;
    async fn slow(ms: u32) -> u32;
    async fn never();
}

/// Finishes on the first poll → the value must be returned directly without a PROMISE.
#[wloop::export]
async fn ready_now(v: i32) -> i32 {
    v * 2
}

#[wloop::export]
async fn sleep_then(ms: u32, v: String) -> String {
    rt::sleep(ms).await;
    v
}

#[wloop::export]
async fn async_add_via_host(a: i32, b: i32) -> i32 {
    add_async(a, b).await
}

#[wloop::export]
async fn async_fail_via_host(msg: String) -> String {
    match fail_async(&msg).await {
        Ok(v) => format!("unexpected ok: {v}"),
        Err(e) => format!("caught {}: {}", e.category_name(), e.message.unwrap_or_default()),
    }
}

#[wloop::export]
async fn async_fail(code: u32, msg: String) -> Result<(), Error> {
    rt::sleep(1).await;
    Err(Error::guest(code, msg))
}

/// Runs `n` sleeps concurrently and returns the elapsed time (ms).
#[wloop::export]
async fn parallel_sleeps(n: u32, ms: u32) -> i64 {
    let start = rt::now_ms();
    rt::join_all((0..n).map(|_| rt::sleep(ms))).await;
    rt::now_ms() - start
}

/// Runs `n` async Host calls concurrently.
#[wloop::export]
async fn parallel_host_adds(n: u32) -> i64 {
    let r = rt::join_all((0..n as i32).map(|i| add_async(i, i))).await;
    r.iter().map(|&v| v as i64).sum()
}

/// Tries to finish a Host operation taking `work_ms` within `limit_ms`. On timeout, the Host operation is cancelled.
#[wloop::export]
async fn slow_with_timeout(work_ms: u32, limit_ms: u32) -> Result<u32, Error> {
    rt::timeout(limit_ms, slow(work_ms)).await
}

#[wloop::export]
async fn wait_never() {
    never().await
}

/// Waits forever with no Host operation pending → DEADLOCK.
#[wloop::export]
async fn wait_forever() {
    std::future::pending::<()>().await
}

/// Yields `n` times (poll budget / YIELD test).
#[wloop::export]
async fn yield_many(n: u32) -> u32 {
    for _ in 0..n {
        rt::yield_now().await;
    }
    n
}

#[wloop::export]
async fn panic_later(ms: u32) {
    rt::sleep(ms).await;
    panic!("late panic");
}

/// Spawns a background task and returns immediately. The task logs after `ms`.
#[wloop::export]
fn spawn_logger(ms: u32, msg: String) {
    rt::spawn(async move {
        rt::sleep(ms).await;
        wloop::info!("{msg}");
    });
}

/// Sends and receives large data inside an async export.
#[wloop::export]
async fn async_echo_bytes(ms: u32, data: Vec<u8>) -> Vec<u8> {
    rt::sleep(ms).await;
    data
}

/// `[live tasks, ready tasks, host waits, outstanding promise cells]`
#[wloop::export]
fn rt_stats() -> Vec<u32> {
    let (a, b, c, d) = rt::stats();
    vec![a as u32, b as u32, c as u32, d as u32]
}

// ---------------------------------------------------------------------------
// wloop_std (optional Host module, spec Appendix D)
// ---------------------------------------------------------------------------

wloop_std::register_getrandom!();

#[wloop::export]
fn std_random_bytes(len: u32) -> Result<Vec<u8>, Error> {
    wloop_std::random_bytes(len as usize)
}

/// Goes through getrandom's custom backend, i.e. register_getrandom!.
#[wloop::export]
fn std_getrandom(len: u32) -> Result<Vec<u8>, Error> {
    let mut buf = vec![0; len as usize];
    getrandom::fill(&mut buf).map_err(|e| Error::guest(1, format!("getrandom: {e}")))?;
    Ok(buf)
}

#[wloop::export]
fn std_unix_time_ms() -> i64 {
    wloop_std::unix_time_ms()
}

/// Seconds since the Unix epoch via `SystemTime` (which would panic on wasm32-unknown-unknown without wloop_std).
#[wloop::export]
fn std_system_time_secs() -> u64 {
    wloop_std::system_time().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}
