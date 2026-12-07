// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Node implementation of the Host module `wloop_http` (see rust/guest/wloop-http).
// Kept out of @wloop/host so that the core runtime has no HTTP dependency.

import { Category, WloopError, type HostCallContext, type HostFunction } from "@wloop/host";

/** `HOST` category error codes (same as wloop_http::code). */
export const HttpErrorCode = {
  INVALID_URL: 1,
  DENIED: 2,
  NETWORK: 3,
  TOO_LARGE: 4,
  CONNECT: 5,
  TOO_MANY_REDIRECTS: 6,
} as const;

const MAX_REDIRECTS = 20;
const REDIRECT_STATUSES = new Set([301, 302, 303, 307, 308]);
/** Request headers dropped when a redirect turns the request into a body-less GET. */
const BODY_HEADERS = new Set(["content-type", "content-length", "content-encoding", "content-language", "content-location"]);
/** Request headers dropped when a redirect changes origin. */
const CREDENTIAL_HEADERS = new Set(["authorization", "proxy-authorization", "cookie"]);

/**
 * `cause.code` values that undici/Node report only while setting up a connection (DNS, TCP connect, TLS handshake),
 * i.e. before any byte of the request was written. Anything else stays NETWORK (the request may have been sent).
 */
const CONNECT_CODES = new Set([
  "ENOTFOUND", "EAI_AGAIN", "EAI_NONAME", "EAI_FAIL",
  "ECONNREFUSED", "EHOSTUNREACH", "ENETUNREACH", "EADDRNOTAVAIL",
  "UND_ERR_CONNECT_TIMEOUT",
  "ERR_TLS_CERT_ALTNAME_INVALID", "DEPTH_ZERO_SELF_SIGNED_CERT", "SELF_SIGNED_CERT_IN_CHAIN",
  "UNABLE_TO_VERIFY_LEAF_SIGNATURE", "UNABLE_TO_GET_ISSUER_CERT", "UNABLE_TO_GET_ISSUER_CERT_LOCALLY",
  "CERT_HAS_EXPIRED", "CERT_NOT_YET_VALID", "CERT_REVOKED", "CERT_UNTRUSTED", "CERT_REJECTED", "HOSTNAME_MISMATCH",
  "ERR_SSL_WRONG_VERSION_NUMBER", "ERR_SSL_SSLV3_ALERT_HANDSHAKE_FAILURE", "ERR_SSL_TLSV1_ALERT_PROTOCOL_VERSION",
  "ERR_SSL_UNSUPPORTED_PROTOCOL", "ERR_SSL_NO_PROTOCOLS_AVAILABLE",
]);

function isConnectFailure(e: unknown): boolean {
  if (typeof e !== "object" || e === null) return false;
  const { code, errors } = e as { code?: unknown; errors?: unknown };
  if (typeof code === "string" && CONNECT_CODES.has(code)) return true;
  // Happy Eyeballs (autoSelectFamily) reports one failure per address as an AggregateError.
  return Array.isArray(errors) && errors.length > 0 && errors.every(isConnectFailure);
}

export interface HttpOptions {
  /** Allowed host names, or a predicate. If omitted, every http/https URL is allowed. */
  allow?: string[] | ((url: URL) => boolean);
  /** Response body limit (default 16 MiB). */
  maxBodyBytes?: number;
  /** Value used when the Guest gives no timeout (default 30 s). */
  defaultTimeoutMs?: number;
  /**
   * fetch implementation to use (default: global fetch). Swap it out to use a proxy, etc. It is always called with
   * `redirect: "manual"` (redirects are followed here so that every hop is checked) and must honour that.
   */
  fetch?: typeof fetch;
}

const hostError = (code: number, msg: string, cause?: unknown) => new WloopError(Category.HOST, code, msg, { cause });

function isAllowed(url: URL, allow: HttpOptions["allow"]): boolean {
  if (allow === undefined) return true;
  if (typeof allow === "function") return allow(url);
  const host = url.hostname.toLowerCase();
  return allow.some((a) => {
    const p = a.toLowerCase();
    return p.startsWith("*.") ? host.endsWith(p.slice(1)) : host === p;
  });
}

async function readBody(res: Response, limit: number): Promise<Uint8Array> {
  const declared = Number(res.headers.get("content-length") ?? NaN);
  if (declared > limit) {
    await res.body?.cancel();
    throw hostError(HttpErrorCode.TOO_LARGE, `response body (${declared} bytes) exceeds ${limit} bytes`);
  }
  if (!res.body) return new Uint8Array(0);
  const chunks: Uint8Array[] = [];
  let total = 0;
  const reader = res.body.getReader();
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.length;
    if (total > limit) {
      await reader.cancel();
      throw hostError(HttpErrorCode.TOO_LARGE, `response body exceeds ${limit} bytes`);
    }
    chunks.push(value);
  }
  const out = new Uint8Array(total);
  let off = 0;
  for (const c of chunks) {
    out.set(c, off);
    off += c.length;
  }
  return out;
}

/** The `wloop_http` module to put in `imports`. */
export function httpImports(options: HttpOptions = {}): Record<string, Record<string, HostFunction>> {
  const limit = options.maxBodyBytes ?? 16 * 1024 * 1024;
  const fetchImpl = options.fetch ?? globalThis.fetch;

  /** Parses and checks a URL (the original one or a redirect target) against the scheme rule and the allowlist. */
  const checkUrl = (raw: string, base?: URL): URL => {
    let url: URL;
    try {
      url = new URL(raw, base);
    } catch {
      throw hostError(HttpErrorCode.INVALID_URL, base ? `invalid redirect location: ${raw}` : `invalid URL: ${raw}`);
    }
    if (url.protocol !== "http:" && url.protocol !== "https:") {
      throw hostError(HttpErrorCode.INVALID_URL, `unsupported scheme: ${url.protocol}`);
    }
    if (!isAllowed(url, options.allow)) throw hostError(HttpErrorCode.DENIED, `host not allowed: ${url.hostname}`);
    return url;
  };

  const doFetch = async (
    method: string,
    rawUrl: string,
    headers: Array<[string, string]>,
    body: Uint8Array | undefined,
    timeoutMs: number | undefined,
    redirect: string | undefined,
    ctx: HostCallContext,
  ): Promise<unknown> => {
    if (redirect !== undefined && redirect !== "follow" && redirect !== "manual") {
      throw new WloopError(Category.INVALID_ARGUMENT, 0, `unsupported redirect mode: ${redirect}`);
    }
    let url = checkUrl(rawUrl);

    const limitMs = timeoutMs ?? options.defaultTimeoutMs ?? 30_000;
    const timeout = AbortSignal.timeout(limitMs);
    const signal = AbortSignal.any([ctx.signal, timeout]);
    let reqMethod = method;
    let reqHeaders = headers;
    let reqBody = body && body.length ? (body as Uint8Array<ArrayBuffer>) : undefined;
    try {
      for (let hops = 0; ; hops++) {
        const res = await fetchImpl(url, { method: reqMethod, headers: reqHeaders, body: reqBody, signal, redirect: "manual" });
        const location = res.headers.get("location");
        if (redirect === "manual" || !REDIRECT_STATUSES.has(res.status) || location === null) {
          const data = await readBody(res, limit);
          return [res.status, [...res.headers], data];
        }
        await res.body?.cancel();
        if (hops === MAX_REDIRECTS) {
          throw hostError(HttpErrorCode.TOO_MANY_REDIRECTS, `${method} ${rawUrl}: more than ${MAX_REDIRECTS} redirects`);
        }
        const next = checkUrl(location, url);
        const upper = reqMethod.toUpperCase();
        if ((res.status === 303 && upper !== "HEAD") || ((res.status === 301 || res.status === 302) && upper === "POST")) {
          reqMethod = "GET";
          reqBody = undefined;
          reqHeaders = reqHeaders.filter(([k]) => !BODY_HEADERS.has(k.toLowerCase()));
        }
        if (next.origin !== url.origin) reqHeaders = reqHeaders.filter(([k]) => !CREDENTIAL_HEADERS.has(k.toLowerCase()));
        url = next;
      }
    } catch (e) {
      if (e instanceof WloopError) throw e;
      if (ctx.signal.aborted) throw new WloopError(Category.CANCELLED, 0, `${method} ${url} cancelled`, { cause: e });
      if (timeout.aborted) throw new WloopError(Category.TIMEOUT, 0, `${method} ${url} timed out after ${limitMs} ms`, { cause: e });
      const cause = (e as { cause?: { message?: string } }).cause;
      const code = isConnectFailure(cause) ? HttpErrorCode.CONNECT : HttpErrorCode.NETWORK;
      throw hostError(code, `${reqMethod} ${url} failed: ${cause?.message ?? (e as Error).message}`, e);
    }
  };

  return { wloop_http: { fetch: doFetch as HostFunction } };
}
