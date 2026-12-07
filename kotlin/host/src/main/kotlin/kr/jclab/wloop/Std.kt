// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// The optional Host module `wloop_std` (spec/ABI.md Appendix D): secure random bytes and wall-clock time, which
// wasm32-unknown-unknown guests cannot get on their own. Used by the Rust crate `wloop-std`.
package kr.jclab.wloop

import java.security.SecureRandom

/** Largest `random_bytes` request a Host has to serve (spec Appendix D). */
private const val MAX_RANDOM_BYTES = 1 shl 20

private val secureRandom by lazy { SecureRandom() }

/** The `wloop_std` module to add to `imports`, e.g. `imports = stdImports() + imports { ... }`. */
fun stdImports(): Imports = imports {
    module("wloop_std") {
        function("random_bytes") { len: UInt ->
            if (len > MAX_RANDOM_BYTES.toUInt()) {
                throw WloopException.invalidArgument("wloop_std.random_bytes: len must be at most $MAX_RANDOM_BYTES, got $len")
            }
            ByteArray(len.toInt()).also { secureRandom.nextBytes(it) }
        }
        function("unix_time_ms") { System.currentTimeMillis() }
    }
}
