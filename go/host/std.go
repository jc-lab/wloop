// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

import (
	"crypto/rand"
	"fmt"
	"time"
)

// maxRandomBytes is the largest wloop_std.random_bytes request a Host has to serve (spec Appendix D).
const maxRandomBytes = 1 << 20

// StdImports returns the optional Host module wloop_std (spec/ABI.md Appendix D): secure random bytes and
// wall-clock time, which wasm32-unknown-unknown guests cannot get on their own. Used by the Rust crate wloop-std.
// Merge it into Config.Imports, e.g. myImports.Merge(wloop.StdImports()).
func StdImports() Imports {
	return Imports{"wloop_std": {
		"random_bytes": Func(func(n uint32) ([]byte, error) {
			if n > maxRandomBytes {
				return nil, &Error{Category: CategoryInvalidArgument, Message: fmt.Sprintf("wloop_std.random_bytes: len must be at most %d, got %d", maxRandomBytes, n)}
			}
			b := make([]byte, n)
			if _, err := rand.Read(b); err != nil {
				return nil, err
			}
			return b, nil
		}),
		"unix_time_ms": Func(func() int64 { return time.Now().UnixMilli() }),
	}}
}
