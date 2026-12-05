// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop_test

// Shared test helpers: conformance guest paths and the `app` module imports (see rust/conformance/src/lib.rs).
// Build first: cargo build --release --target wasm32-unknown-unknown -p wloop-conformance -p http-fetch-guest

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	wloop "github.com/jc-lab/wloop/go/host"
)

func wasmPath(name string) string {
	return filepath.Join("..", "..", "target", "wasm32-unknown-unknown", "release", name)
}

var (
	wasmCache   = map[string][]byte{}
	wasmCacheMu sync.Mutex
)

func readWasm(t testing.TB, name string) []byte {
	t.Helper()
	wasmCacheMu.Lock()
	defer wasmCacheMu.Unlock()
	if b, ok := wasmCache[name]; ok {
		return b
	}
	b, err := os.ReadFile(wasmPath(name))
	if err != nil {
		t.Fatalf("%v (build the guests first: cargo build --release --target wasm32-unknown-unknown -p wloop-conformance -p http-fetch-guest)", err)
	}
	wasmCache[name] = b
	return b
}

type probe struct {
	slowCalls   atomic.Int32
	slowAborted atomic.Int32
	mu          sync.Mutex
	logs        []logLine
}

type logLine struct {
	level wloop.LogLevel
	msg   string
}

func (p *probe) log(l wloop.LogLevel, m string) {
	p.mu.Lock()
	p.logs = append(p.logs, logLine{l, m})
	p.mu.Unlock()
}

func (p *probe) takeLogs() []logLine {
	p.mu.Lock()
	defer p.mu.Unlock()
	out := p.logs
	p.logs = nil
	return out
}

// appImports is the `app` module required by the conformance guest.
func appImports(p *probe) wloop.Imports {
	return wloop.Imports{"app": {
		"greet": wloop.Func(func(name string) string { return "hello, " + name }),
		"add":   wloop.Func(func(a, b int32) int32 { return a + b }),
		"fail":  wloop.Func(func(msg string) (string, error) { return "", errors.New(msg) }),
		"echo":  func(_ *wloop.HostCall, args []any) (any, error) { return args[0], nil },
		"add_async": wloop.AsyncFunc(func(ctx context.Context, a, b int32) int32 {
			time.Sleep(time.Millisecond)
			return a + b
		}),
		"fail_async": wloop.AsyncFunc(func(msg string) error {
			time.Sleep(time.Millisecond)
			return errors.New(msg)
		}),
		"slow": wloop.AsyncFunc(func(ctx context.Context, ms uint32) (uint32, error) {
			p.slowCalls.Add(1)
			select {
			case <-time.After(time.Duration(ms) * time.Millisecond):
				return ms, nil
			case <-ctx.Done():
				p.slowAborted.Add(1)
				return 0, context.Cause(ctx)
			}
		}),
		"never": wloop.AsyncFunc(func(ctx context.Context) error {
			<-ctx.Done()
			return ctx.Err()
		}),
	}}
}

type loadOpts struct {
	maxPages       uint32
	pollBudget     uint32
	noDeadlock     bool
	overrides      map[string]wloop.HostFunc
	extraImports   wloop.Imports
	wasm           string
	skipAppImports bool
}

func load(t testing.TB, o loadOpts) (*wloop.Instance, *probe) {
	t.Helper()
	p := &probe{}
	imports := wloop.Imports{}
	if !o.skipAppImports {
		imports = appImports(p)
		for k, f := range o.overrides {
			imports["app"][k] = f
		}
	}
	imports = imports.Merge(o.extraImports)
	name := o.wasm
	if name == "" {
		name = "wloop_conformance.wasm"
	}
	inst, err := wloop.New(context.Background(), readWasm(t, name), wloop.Config{
		Imports:                  imports,
		MaxPages:                 o.maxPages,
		PollBudget:               o.pollBudget,
		DisableDeadlockDetection: o.noDeadlock,
		Log:                      p.log,
	})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = inst.Close(context.Background()) })
	return inst, p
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
	if pattern != "" && !matches(pattern, err.Error()) {
		t.Fatalf("message %q does not match %q", err.Error(), pattern)
	}
}
