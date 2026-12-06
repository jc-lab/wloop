// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloophttp_test

// Build first: cargo build --release --target wasm32-unknown-unknown -p http-fetch-guest

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"testing"
	"time"

	wloop "github.com/jc-lab/wloop/go/host"
)

func readWasm(t testing.TB, name string) []byte {
	t.Helper()
	b, err := os.ReadFile(filepath.Join("..", "..", "..", "target", "wasm32-unknown-unknown", "release", name))
	if err != nil {
		t.Fatalf("%v (build the guest first: cargo build --release --target wasm32-unknown-unknown -p http-fetch-guest)", err)
	}
	return b
}

func call(t testing.TB, inst *wloop.Instance, name string, args ...any) any {
	t.Helper()
	v, err := inst.Call(context.Background(), name, args...)
	if err != nil {
		t.Fatalf("%s: %v", name, err)
	}
	return v
}

func callErr(t testing.TB, inst *wloop.Instance, name string, args ...any) *wloop.Error {
	t.Helper()
	v, err := inst.Call(context.Background(), name, args...)
	if err == nil {
		t.Fatalf("%s: expected an error, got %#v", name, v)
	}
	var we *wloop.Error
	if !errors.As(err, &we) {
		t.Fatalf("%s: expected *wloop.Error, got %T %v", name, err, err)
	}
	return we
}

func wantErr(t testing.TB, err *wloop.Error, c wloop.Category, pattern string) {
	t.Helper()
	if err.Category != c {
		t.Fatalf("category = %s, want %s (%v)", err.Category, c, err)
	}
	if pattern != "" && !regexp.MustCompile(pattern).MatchString(err.Error()) {
		t.Fatalf("message %q does not match %q", err.Error(), pattern)
	}
}

func eq(t testing.TB, got, want any, what ...any) {
	t.Helper()
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("%v: got %#v, want %#v", what, got, want)
	}
}

func ok(t testing.TB, cond bool, what ...any) {
	t.Helper()
	if !cond {
		t.Fatal(what...)
	}
}

func eventually(t testing.TB, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(2 * time.Millisecond)
	}
}
