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
} as const;

export interface HttpOptions {
  /** Allowed host names, or a predicate. If omitted, every http/https URL is allowed. */
  allow?: string[] | ((url: URL) => boolean);
  /** Response body limit (default 16 MiB). */
  maxBodyBytes?: number;
  /** Value used when the Guest gives no timeout (default 30 s). */
  defaultTimeoutMs?: number;
  /** fetch implementation to use (default: global fetch). Swap it out to use a proxy, etc. */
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

  const doFetch = async (
    method: string,
    rawUrl: string,
    headers: Array<[string, string]>,
    body: Uint8Array | undefined,
    timeoutMs: number | undefined,
    ctx: HostCallContext,
  ): Promise<unknown> => {
    let url: URL;
    try {
      url = new URL(rawUrl);
    } catch {
      throw hostError(HttpErrorCode.INVALID_URL, `invalid URL: ${rawUrl}`);
    }
    if (url.protocol !== "http:" && url.protocol !== "https:") {
      throw hostError(HttpErrorCode.INVALID_URL, `unsupported scheme: ${url.protocol}`);
    }
    if (!isAllowed(url, options.allow)) throw hostError(HttpErrorCode.DENIED, `host not allowed: ${url.hostname}`);

    const limitMs = timeoutMs ?? options.defaultTimeoutMs ?? 30_000;
    const timeout = AbortSignal.timeout(limitMs);
    const signal = AbortSignal.any([ctx.signal, timeout]);
    try {
      const res = await fetchImpl(url, {
        method,
        headers,
        body: body && body.length ? (body as Uint8Array<ArrayBuffer>) : undefined,
        signal,
        redirect: "follow",
      });
      const data = await readBody(res, limit);
      return [res.status, [...res.headers], data];
    } catch (e) {
      if (e instanceof WloopError) throw e;
      if (ctx.signal.aborted) throw new WloopError(Category.CANCELLED, 0, `${method} ${url} cancelled`, { cause: e });
      if (timeout.aborted) throw new WloopError(Category.TIMEOUT, 0, `${method} ${url} timed out after ${limitMs} ms`, { cause: e });
      const cause = (e as { cause?: { message?: string } }).cause?.message;
      throw hostError(HttpErrorCode.NETWORK, `${method} ${url} failed: ${cause ?? (e as Error).message}`, e);
    }
  };

  return { wloop_http: { fetch: doFetch as HostFunction } };
}
