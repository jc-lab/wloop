// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! wloop conformance guest that embeds QuickJS (C). It is built for two targets (spec/ABI.md Appendix E):
//!
//! - `wasm32-wasip1`: QuickJS links wasi-libc, so the module imports `wasi_snapshot_preview1`, which the Hosts fill
//!   when WASI is turned on. The `wasi_*` exports exercise WASI through Rust std.
//! - `wasm32-unknown-unknown`: rquickjs replaces the libc OS layer with its own shim, whose only import is
//!   `env.__rquickjs_host_now_us() -> f64` (microseconds since the Unix epoch). That is not a TV function, so the
//!   Host test supplies it as a *raw import*.
//!
//! Both import the wloop runtime and the optional Host modules `wloop_std` and `wloop_http`; a Host test must provide
//! `wloop_std` (`stdImports()` / `wloop.StdImports()`) and `wloop_http.fetch` (the real module, or a stub when the
//! test does not call [`js_eval_fetch`]).
//!
//! Build (needs wasi-sdk; see README.md):
//! ```sh
//! WASI_SDK=/opt/wasi-sdk cargo build --release --target wasm32-wasip1 -p wloop-conformance-js
//! CC_wasm32_unknown_unknown=/opt/wasi-sdk/bin/clang cargo build --release --target wasm32-unknown-unknown -p wloop-conformance-js
//! ```

use rquickjs::{CatchResultExt, Context, Ctx, Function, Runtime, Value};
use std::sync::atomic::{AtomicU32, Ordering};
use wloop::Error;
use wloop_http::{Request, fetch};

// ---------------------------------------------------------------------------
// Reactor initialization
// ---------------------------------------------------------------------------

/// Counts runs of the static constructor below. `_initialize` (the reactor entry the wloop crate defines) runs
/// `__wasm_call_ctors`, so this is 1 exactly when the Host called `_initialize` once.
static CTOR_RUNS: AtomicU32 = AtomicU32::new(0);

extern "C" fn count_ctor() {
    CTOR_RUNS.fetch_add(1, Ordering::SeqCst);
}

#[used]
#[unsafe(link_section = ".init_array")]
static CTOR: extern "C" fn() = count_ctor;

#[wloop::export]
fn ctor_runs() -> u32 {
    CTOR_RUNS.load(Ordering::SeqCst)
}

// ---------------------------------------------------------------------------
// QuickJS
// ---------------------------------------------------------------------------

/// JS exceptions come back as GUEST errors with this code and the exception (message and stack) as the message.
const JS_EXCEPTION: u32 = 1;

/// The globals every script sees:
/// - `console.log(...)` / `console.error(...)`: write a line to WASI stdout / stderr (the Host logs it);
/// - `wloop.now()`: `wloop_std.unix_time_ms`;
/// - `wloop.randomBytes(n)`: `wloop_std.random_bytes`, as an array of numbers.
const PRELUDE: &str = r#"
globalThis.console = {
  log: (...a) => __print(1, a.map(String).join(" ")),
  error: (...a) => __print(2, a.map(String).join(" ")),
};
"#;

fn install_globals(ctx: &Ctx<'_>) -> rquickjs::Result<()> {
    let g = ctx.globals();
    g.set(
        "__print",
        Function::new(ctx.clone(), |fd: i32, line: String| {
            if fd == 2 {
                eprintln!("{line}");
            } else {
                println!("{line}");
            }
        })?,
    )?;
    let w = rquickjs::Object::new(ctx.clone())?;
    w.set("now", Function::new(ctx.clone(), || wloop_std::unix_time_ms() as f64)?)?;
    w.set(
        "randomBytes",
        Function::new(ctx.clone(), |n: u32| wloop_std::random_bytes(n as usize).unwrap_or_default())?,
    )?;
    g.set("wloop", w)?;
    ctx.eval::<(), _>(PRELUDE)
}

/// Runs `src` in a fresh runtime with `body` (if any) as a global, and returns `JSON.stringify(result)`
/// (`"undefined"` when that is undefined).
fn eval(src: String, body: Option<String>) -> Result<String, Error> {
    let qjs = |e: rquickjs::Error| Error::guest(JS_EXCEPTION, format!("quickjs: {e}"));
    let rt = Runtime::new().map_err(qjs)?;
    rt.set_memory_limit(256 << 20);
    let cx = Context::full(&rt).map_err(qjs)?;
    cx.with(|ctx| {
        install_globals(&ctx).map_err(qjs)?;
        if let Some(b) = body {
            ctx.globals().set("body", b).map_err(qjs)?;
        }
        let v: Value = ctx.eval(src).catch(&ctx).map_err(|e| Error::guest(JS_EXCEPTION, e.to_string()))?;
        match ctx.json_stringify(v).catch(&ctx).map_err(|e| Error::guest(JS_EXCEPTION, e.to_string()))? {
            Some(s) => s.to_string().map_err(qjs),
            None => Ok("undefined".into()),
        }
    })
}

/// Evaluates a script with QuickJS and returns `JSON.stringify` of its completion value.
#[wloop::export]
fn js_eval(src: String) -> Result<String, Error> {
    eval(src, None)
}

/// Fetches `url` through `wloop_http`, then evaluates `src` with the response body as the global `body`.
#[wloop::export]
async fn js_eval_fetch(url: String, src: String) -> Result<String, Error> {
    let body = fetch(Request::get(&url)).await?.error_for_status()?.into_text()?;
    eval(src, Some(body))
}

// ---------------------------------------------------------------------------
// WASI through Rust std (wasm32-wasip1 only)
// ---------------------------------------------------------------------------

#[cfg(target_os = "wasi")]
mod wasi {
    use super::*;
    use std::io::Write;

    /// Writes `out` to stdout and `err` to stderr as given (no newline added) and flushes both (`fd_write`).
    #[wloop::export]
    fn wasi_print(out: String, err: String) {
        let mut o = std::io::stdout();
        let _ = o.write_all(out.as_bytes()).and_then(|_| o.flush());
        let mut e = std::io::stderr();
        let _ = e.write_all(err.as_bytes()).and_then(|_| e.flush());
    }

    /// `proc_exit(code)`: the Host must end the call as a trap.
    #[wloop::export]
    fn wasi_exit(code: u32) {
        std::process::exit(code as i32)
    }

    /// `len` bytes from `getrandom` (`random_get`).
    #[wloop::export]
    fn wasi_random(len: u32) -> Result<Vec<u8>, Error> {
        let mut buf = vec![0; len as usize];
        getrandom::fill(&mut buf).map_err(|e| Error::guest(2, format!("random_get: {e}")))?;
        Ok(buf)
    }

    /// Milliseconds since the Unix epoch from `SystemTime::now()` (`clock_time_get(REALTIME)`).
    #[wloop::export]
    fn wasi_time_ms() -> i64 {
        std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(-1)
    }

    /// The arguments (`args_get`), one per line.
    #[wloop::export]
    fn wasi_args() -> String {
        std::env::args().collect::<Vec<_>>().join("\n")
    }

    /// The environment (`environ_get`) as `KEY=value` lines, in the order the Host passed it.
    #[wloop::export]
    fn wasi_env() -> String {
        std::env::vars().map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join("\n")
    }

    /// All of stdin (`fd_read` on fd 0).
    #[wloop::export]
    fn wasi_stdin() -> Result<String, Error> {
        let mut s = String::new();
        std::io::Read::read_to_string(&mut std::io::stdin(), &mut s).map_err(|e| Error::guest(3, format!("stdin: {e}")))?;
        Ok(s)
    }

    /// The contents of `path` (a preopened directory, `path_open` and `fd_read`).
    #[wloop::export]
    fn wasi_read_file(path: String) -> Result<String, Error> {
        std::fs::read_to_string(&path).map_err(|e| Error::guest(4, format!("{path}: {e}")))
    }
}
