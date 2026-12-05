// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop_test

import (
	"context"
	"strings"
	"testing"

	wloop "github.com/jc-lab/wloop/go/host"
)

func BenchmarkCallAdd(b *testing.B) {
	inst, _ := load(b, loadOpts{})
	ctx := context.Background()
	for b.Loop() {
		if _, err := inst.Call(ctx, "add", int32(1), int32(2)); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkEchoString16(b *testing.B) {
	inst, _ := load(b, loadOpts{})
	ctx := context.Background()
	s := strings.Repeat("x", 16)
	for b.Loop() {
		if _, err := inst.Call(ctx, "echo_string", s); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkEchoBytes100K(b *testing.B) {
	inst, _ := load(b, loadOpts{})
	ctx := context.Background()
	data := make([]byte, 100_000)
	b.SetBytes(int64(len(data)))
	for b.Loop() {
		if _, err := inst.Call(ctx, "echo_bytes", data); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkAsyncHostAdd(b *testing.B) {
	// Non-waiting async import: measures only the loop round-trip cost
	inst, _ := load(b, loadOpts{overrides: map[string]wloop.HostFunc{
		"add_async": wloop.AsyncFunc(func(a, b int32) int32 { return a + b }),
	}})
	ctx := context.Background()
	for b.Loop() {
		if _, err := inst.Call(ctx, "async_add_via_host", int32(1), int32(2)); err != nil {
			b.Fatal(err)
		}
	}
}
