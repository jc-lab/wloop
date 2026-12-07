// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Shared test helpers: conformance guest paths and the `app` module import implementation (see the header of rust/conformance/src/lib.rs).

import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { Category, Codec, WloopError, WloopStruct, stdImports, type HostCallContext, type HostFunction } from "../src/index.ts";

export const CONFORMANCE_WASM = fileURLToPath(
  new URL("../../../target/wasm32-unknown-unknown/release/wloop_conformance.wasm", import.meta.url),
);

export interface Probe {
  slowCalls: number;
  slowAborted: number;
}

/** The `app` (and optional `wloop_std`) imports required by the conformance guest. Parts of `app` can be replaced via `overrides`. */
export function appImports(probe: Probe = { slowCalls: 0, slowAborted: 0 }, overrides: Record<string, HostFunction> = {}) {
  return {
    ...stdImports(),
    app: {
      greet: (name: string) => `hello, ${name}`,
      add: (a: number, b: number) => a + b,
      fail: (msg: string) => {
        throw new Error(msg);
      },
      fail_detail: (json: string) => {
        throw new WloopError(Category.HOST, 9, "with detail", { detail: new WloopStruct(Codec.JSON, new TextEncoder().encode(json)) });
      },
      echo: (v: unknown) => v,
      add_async: async (a: number, b: number) => {
        await delay(1);
        return a + b;
      },
      fail_async: async (msg: string) => {
        await delay(1);
        throw new Error(msg);
      },
      slow: (ms: number, ctx: HostCallContext) =>
        new Promise((resolve, reject) => {
          probe.slowCalls++;
          const t = setTimeout(() => resolve(ms), ms);
          ctx.signal.addEventListener("abort", () => {
            clearTimeout(t);
            probe.slowAborted++;
            reject(ctx.signal.reason);
          });
        }),
      never: () => new Promise(() => {}),
      ...overrides,
    } as Record<string, HostFunction>,
  };
}
