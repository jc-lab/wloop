// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// The optional Host module `wloop_std` (spec/ABI.md Appendix D): secure random bytes and wall-clock time, which
// wasm32-unknown-unknown guests cannot get on their own. Used by the Rust crate `wloop-std`.

import { T } from "./codec.ts";
import { WloopError } from "./errors.ts";
import type { HostFunction } from "./instance.ts";

/** Largest `random_bytes` request a Host has to serve (spec Appendix D). */
const MAX_RANDOM_BYTES = 1 << 20;
/** crypto.getRandomValues fills at most 64 KiB per call. */
const GET_RANDOM_VALUES_LIMIT = 65_536;

/** The `wloop_std` module to put in `imports`, e.g. `imports: { ...stdImports(), app: {...} }`. */
export function stdImports(): Record<string, Record<string, HostFunction>> {
  return {
    wloop_std: {
      random_bytes: (len: number) => {
        if (!Number.isInteger(len) || len < 0 || len > MAX_RANDOM_BYTES) {
          throw WloopError.invalidArgument(`wloop_std.random_bytes: len must be at most ${MAX_RANDOM_BYTES}, got ${len}`);
        }
        const out = new Uint8Array(len);
        for (let off = 0; off < len; off += GET_RANDOM_VALUES_LIMIT) {
          crypto.getRandomValues(out.subarray(off, Math.min(len, off + GET_RANDOM_VALUES_LIMIT)));
        }
        return out;
      },
      unix_time_ms: () => T.i64(Date.now()),
    },
  };
}
