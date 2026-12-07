// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! wloop example: async HTTP requests inside wasm.
//!
//! - `fetch_title(url)`: fetches a page and extracts its `<title>`.
//! - `fetch_titles(urls)`: fetches multiple pages **concurrently**.
//! - `post_echo(url, body)`: sends a POST request and returns the response body.
//! - `request(method, url, headers, body, manual_redirect)`: a raw request, used by the Host tests.

use wloop::{rt, Error};
use wloop_http::{fetch, Redirect, Request};

/// Finds the `<title>` content in HTML (case-insensitive, whitespace normalized).
fn extract_title(html: &str) -> Option<String> {
    let lower = html.to_ascii_lowercase();
    let open = lower.find("<title")?;
    let start = open + lower[open..].find('>')? + 1;
    let end = start + lower[start..].find("</title")?;
    Some(html[start..end].split_whitespace().collect::<Vec<_>>().join(" "))
}

#[wloop::export]
async fn fetch_title(url: String) -> Result<String, Error> {
    wloop::debug!("GET {url}");
    let resp = fetch(Request::get(&url).header("accept", "text/html").timeout_ms(10_000)).await?.error_for_status()?;
    let html = resp.text()?;
    extract_title(html).ok_or_else(|| Error::guest(404, format!("no <title> in {url}")))
}

/// Requests all URLs concurrently. Results are in the same order as the input.
#[wloop::export]
async fn fetch_titles(urls: Vec<String>) -> Vec<Result<String, Error>> {
    rt::join_all(urls.into_iter().map(fetch_title)).await
}

/// Requests with an overall time limit. When the limit is exceeded, in-flight HTTP requests are cancelled.
#[wloop::export]
async fn fetch_title_within(url: String, limit_ms: u32) -> Result<String, Error> {
    rt::timeout(limit_ms, fetch_title(url)).await?
}

#[wloop::export]
async fn post_echo(url: String, body: String) -> Result<String, Error> {
    let resp = fetch(Request::post(&url, body).header("content-type", "text/plain")).await?;
    let status = resp.status;
    Ok(format!("{status} {}", resp.into_text()?))
}

/// Sends a request as given and returns `(status, location header or "", body text)`.
#[wloop::export]
async fn request(
    method: String,
    url: String,
    headers: Vec<(String, String)>,
    body: Option<String>,
    manual_redirect: bool,
) -> Result<(u32, String, String), Error> {
    let mut req = Request::new(method, url).redirect(if manual_redirect { Redirect::Manual } else { Redirect::Follow });
    for (k, v) in headers {
        req = req.header(k, v);
    }
    if let Some(b) = body {
        req = req.body(b);
    }
    let resp = fetch(req).await?;
    let location = resp.header("location").unwrap_or_default().to_string();
    Ok((resp.status as u32, location, resp.into_text()?))
}

#[cfg(test)]
mod tests {
    use super::extract_title;

    #[test]
    fn finds_title() {
        assert_eq!(extract_title("<html><TITLE>\n  Hello   World </title>").as_deref(), Some("Hello World"));
        assert_eq!(extract_title("<title lang=\"en\">x</title>").as_deref(), Some("x"));
        assert_eq!(extract_title("<p>none</p>"), None);
    }
}
