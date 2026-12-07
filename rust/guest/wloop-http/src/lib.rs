// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! Async HTTP client for wloop guests.
//!
//! The actual request is performed by the Host using its own language's HTTP client (Host module `wloop_http`).
//!
//! ```ignore
//! let resp = wloop_http::fetch(Request::get("https://example.com").timeout_ms(5_000)).await?;
//! let html = resp.text()?;
//! ```
//!
//! ## Host module `wloop_http` (spec)
//!
//! | import | Arguments | Result |
//! |---|---|---|
//! | `fetch` | `method: STRING, url: STRING, headers: LIST<LIST[STRING, STRING]>, body: BYTES \| UNIT, timeout_ms: U32 \| UNIT, redirect: STRING \| UNIT` | `PROMISE_H` → `LIST[status: U32, headers: LIST<LIST[STRING, STRING]>, body: BYTES]` |
//!
//! Failures are returned as an ERROR TV. The category is `HOST` (codes in [`code`]) or `TIMEOUT` / `CANCELLED`.
//! Redirect handling is described on [`Redirect`]; the full rules are in spec/ABI.md Appendix C.

use wloop::{category, Error};

/// Error codes for the `HOST` category.
pub mod code {
    /// Invalid URL / unsupported scheme.
    pub const INVALID_URL: u32 = 1;
    /// Rejected by Host policy (allowlist).
    pub const DENIED: u32 = 2;
    /// Failure after a connection was established: the request may have been sent.
    pub const NETWORK: u32 = 3;
    /// Response body exceeds the Host limit.
    pub const TOO_LARGE: u32 = 4;
    /// No connection could be established (DNS, connection refused or timed out, TLS handshake).
    /// The request was not sent, so it is safe to retry elsewhere.
    pub const CONNECT: u32 = 5;
    /// More than 20 redirects.
    pub const TOO_MANY_REDIRECTS: u32 = 6;
}

/// What the Host does with a 3xx response.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Redirect {
    /// Follow redirects (up to 20). Every hop is checked against the Host policy again, a 303 (or a 301/302 for a POST)
    /// continues as a GET without a body, and `authorization` / `proxy-authorization` / `cookie` headers are dropped
    /// when the origin changes.
    #[default]
    Follow,
    /// Return the 3xx response as is. Use this for signed requests, whose signature a redirect would invalidate.
    Manual,
}

impl Redirect {
    fn as_str(self) -> &'static str {
        match self {
            Redirect::Follow => "follow",
            Redirect::Manual => "manual",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Request {
    pub method: String,
    pub url: String,
    pub headers: Vec<(String, String)>,
    pub body: Option<Vec<u8>>,
    pub timeout_ms: Option<u32>,
    pub redirect: Redirect,
}

impl Request {
    pub fn new(method: impl Into<String>, url: impl Into<String>) -> Self {
        Request { method: method.into(), url: url.into(), headers: Vec::new(), body: None, timeout_ms: None, redirect: Redirect::Follow }
    }

    pub fn get(url: impl Into<String>) -> Self {
        Self::new("GET", url)
    }

    pub fn post(url: impl Into<String>, body: impl Into<Vec<u8>>) -> Self {
        Self::new("POST", url).body(body)
    }

    pub fn header(mut self, name: impl Into<String>, value: impl Into<String>) -> Self {
        self.headers.push((name.into(), value.into()));
        self
    }

    pub fn body(mut self, body: impl Into<Vec<u8>>) -> Self {
        self.body = Some(body.into());
        self
    }

    pub fn timeout_ms(mut self, ms: u32) -> Self {
        self.timeout_ms = Some(ms);
        self
    }

    pub fn redirect(mut self, redirect: Redirect) -> Self {
        self.redirect = redirect;
        self
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Response {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub body: Vec<u8>,
}

impl Response {
    pub fn ok(&self) -> bool {
        (200..300).contains(&self.status)
    }

    /// The first matching header value (name is case-insensitive).
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case(name)).map(|(_, v)| v.as_str())
    }

    /// The body as a UTF-8 string.
    pub fn text(&self) -> Result<&str, Error> {
        std::str::from_utf8(&self.body).map_err(|_| Error::new(category::GUEST, 0, "response body is not valid UTF-8"))
    }

    pub fn into_text(self) -> Result<String, Error> {
        String::from_utf8(self.body).map_err(|_| Error::new(category::GUEST, 0, "response body is not valid UTF-8"))
    }

    /// Error if not 2xx.
    pub fn error_for_status(self) -> Result<Self, Error> {
        if self.ok() { Ok(self) } else { Err(Error::new(category::GUEST, self.status as u32, format!("HTTP {}", self.status))) }
    }
}

#[wloop::import(module = "wloop_http")]
unsafe extern "C" {
    #[link_name = "fetch"]
    async fn raw_fetch(
        method: &str,
        url: &str,
        headers: &[(String, String)],
        body: &Option<Vec<u8>>,
        timeout_ms: &Option<u32>,
        redirect: &str,
    ) -> Result<(u32, Vec<(String, String)>, Vec<u8>), Error>;
}

/// Sends an HTTP request. The request starts as soon as this function is called, and dropping the returned future cancels it.
pub fn fetch(req: Request) -> impl std::future::Future<Output = Result<Response, Error>> + 'static {
    let call = raw_fetch(&req.method, &req.url, &req.headers, &req.body, &req.timeout_ms, req.redirect.as_str());
    async move {
        let (status, headers, body) = call.await?;
        Ok(Response { status: status as u16, headers, body })
    }
}
