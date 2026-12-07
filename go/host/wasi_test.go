// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop_test

// Guests that link C code (QuickJS): rust/conformance-js built for wasm32-wasip1 (Host-provided WASI) and for
// wasm32-unknown-unknown (rquickjs' own libc shim, fed by a raw import). spec/ABI.md Appendix E.
// Build first (see README.md):
//   WASI_SDK=... cargo build --release --target wasm32-wasip1 -p wloop-conformance-js
//   CC_wasm32_unknown_unknown=$WASI_SDK/bin/clang cargo build --release --target wasm32-unknown-unknown -p wloop-conformance-js

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	wloop "github.com/jc-lab/wloop/go/host"
	"github.com/tetratelabs/wazero"
)

func readTargetWasm(t testing.TB, target, name string) []byte {
	t.Helper()
	b, err := os.ReadFile(filepath.Join("..", "..", "target", target, "release", name))
	if err != nil {
		t.Fatalf("%v (build rust/conformance-js first, see README.md)", err)
	}
	return b
}

// noHTTP stands in for wloop_http.fetch where a test does not fetch.
var noHTTP = wloop.Imports{"wloop_http": {"fetch": func(*wloop.HostCall, []any) (any, error) {
	return nil, errors.New("no HTTP in this test")
}}}

type logSink struct {
	mu    sync.Mutex
	lines []logLine
}

func (s *logSink) log(l wloop.LogLevel, m string) {
	s.mu.Lock()
	s.lines = append(s.lines, logLine{l, m})
	s.mu.Unlock()
}

func (s *logSink) has(l wloop.LogLevel, m string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, x := range s.lines {
		if x.level == l && x.msg == m {
			return true
		}
	}
	return false
}

func newJS(t *testing.T, target string, cfg wloop.Config) (*wloop.Instance, *logSink) {
	t.Helper()
	sink := &logSink{}
	if cfg.Imports == nil {
		cfg.Imports = wloop.StdImports().Merge(noHTTP)
	}
	if target == "wasm32-wasip1" && cfg.WASI == nil && cfg.RawImports == nil {
		cfg.WASI = &wloop.WASIConfig{}
	}
	cfg.Log = sink.log
	inst, err := wloop.New(context.Background(), readTargetWasm(t, target, "wloop_conformance_js.wasm"), cfg)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = inst.Close(context.Background()) })
	return inst, sink
}

const (
	logInfo = wloop.LogLevel(2)
	logWarn = wloop.LogLevel(3)
)

func TestWASIQuickJS(t *testing.T) {
	inst, sink := newJS(t, "wasm32-wasip1", wloop.Config{})

	eq(t, call(t, inst, "ctor_runs"), uint32(1), "_initialize ran exactly once")
	eq(t, call(t, inst, "js_eval", "1 + 2"), "3")
	eq(t, call(t, inst, "js_eval", `({a: [1, "x"], t: typeof wloop.now()})`), `{"a":[1,"x"],"t":"number"}`)
	// Date.now() reads WASI clock_time_get, wloop.now() reads wloop_std.unix_time_ms.
	eq(t, call(t, inst, "js_eval", "Math.abs(Date.now() - wloop.now()) < 5000"), "true")
	eq(t, call(t, inst, "js_eval", "wloop.randomBytes(16).length"), "16")
	eq(t, call(t, inst, "js_eval", "undefined"), "undefined")

	call(t, inst, "js_eval", `console.log("hi", 1); console.error("bad"); 0`)
	ok(t, sink.has(logInfo, "hi 1"), "stdout line logged at info", sink.lines)
	ok(t, sink.has(logWarn, "bad"), "stderr line logged at warn", sink.lines)

	err := callErr(t, inst, "js_eval", "throw new TypeError('boom')")
	wantErr(t, err, wloop.CategoryGuest, `Error: boom\n\s+at <eval>`)
	eq(t, err.Code, uint32(1))
	eq(t, call(t, inst, "ctor_runs"), uint32(1), "exports are not wrapped with constructors")
}

// wasi-libc's malloc (QuickJS) grows memory directly while the wloop allocator grows it through page_alloc.
func TestWASISharedMemory(t *testing.T) {
	inst, _ := newJS(t, "wasm32-wasip1", wloop.Config{})
	for range 3 {
		eq(t, call(t, inst, "js_eval", "let a = []; for (let i = 0; i < 100000; i++) a.push({i, s: 'v' + i}); a.length"), "100000")
		big := call(t, inst, "js_eval", "'xy'.repeat(1 << 20)").(string)
		eq(t, len(big), 2<<20+2)
		ok(t, strings.HasPrefix(big, `"xyxy`) && strings.HasSuffix(big, `xy"`), "large result intact")
	}
}

func TestWASIStd(t *testing.T) {
	inst, sink := newJS(t, "wasm32-wasip1", wloop.Config{})

	eq(t, call(t, inst, "wasi_args"), "")
	eq(t, call(t, inst, "wasi_env"), "")
	eq(t, call(t, inst, "wasi_stdin"), "")
	wantErr(t, callErr(t, inst, "wasi_read_file", "/etc/hostname"), wloop.CategoryGuest, `/etc/hostname: `)
	r := call(t, inst, "wasi_random", uint32(32)).([]byte)
	eq(t, len(r), 32)
	ok(t, strings.Trim(string(r), "\x00") != "", "random_get returned zeros")
	now := call(t, inst, "wasi_time_ms").(int64)
	ok(t, time.Since(time.UnixMilli(now)).Abs() < 5*time.Second, "clock_time_get is the wall clock", now)

	call(t, inst, "wasi_print", "one\ntwo\npart", "err\n")
	ok(t, sink.has(logInfo, "one") && sink.has(logInfo, "two"), sink.lines)
	ok(t, sink.has(logWarn, "err"), sink.lines)
	ok(t, !sink.has(logInfo, "part"), "a partial line waits for its newline")
	_ = inst.Close(context.Background())
	ok(t, sink.has(logInfo, "part"), "Close flushes a partial line")
}

// syncBuffer is an io.Writer safe to read while the instance writes to it.
type syncBuffer struct {
	mu  sync.Mutex
	buf strings.Builder
}

func (b *syncBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *syncBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func TestWASIConfig(t *testing.T) {
	dir := t.TempDir()
	if err := os.WriteFile(filepath.Join(dir, "data.txt"), []byte("from the host"), 0o644); err != nil {
		t.Fatal(err)
	}
	var stdout, stderr syncBuffer
	inst, sink := newJS(t, "wasm32-wasip1", wloop.Config{WASI: &wloop.WASIConfig{
		Args:   []string{"app", "-v", "two words"},
		Env:    map[string]string{"B": "2", "A": "1=one"},
		Stdin:  []byte("line 1\nline 2\n"),
		Stdout: &stdout,
		Stderr: &stderr,
		Configure: func(c wazero.ModuleConfig) wazero.ModuleConfig {
			return c.WithFSConfig(wazero.NewFSConfig().WithReadOnlyDirMount(dir, "/data"))
		},
	}})

	eq(t, call(t, inst, "wasi_args"), "app\n-v\ntwo words")
	eq(t, call(t, inst, "wasi_env"), "A=1=one\nB=2")
	eq(t, call(t, inst, "wasi_stdin"), "line 1\nline 2\n")
	eq(t, call(t, inst, "wasi_stdin"), "", "stdin is read once per instance")
	eq(t, call(t, inst, "wasi_read_file", "/data/data.txt"), "from the host")
	wantErr(t, callErr(t, inst, "wasi_read_file", "/data/missing"), wloop.CategoryGuest, `/data/missing: `)
	call(t, inst, "wasi_print", "out\npartial", "err\n")
	eq(t, stdout.String(), "out\npartial")
	eq(t, stderr.String(), "err\n")
	ok(t, !sink.has(logInfo, "out") && !sink.has(logWarn, "err"), "given writers replace the log", sink.lines)

	// Each instance reads stdin from the start.
	inst2, _ := newJS(t, "wasm32-wasip1", wloop.Config{WASI: &wloop.WASIConfig{Stdin: []byte("again")}})
	eq(t, call(t, inst2, "wasi_stdin"), "again")
}

func TestWASIOptIn(t *testing.T) {
	wasm := readTargetWasm(t, "wasm32-wasip1", "wloop_conformance_js.wasm")
	newErr := func(cfg wloop.Config) *wloop.Error {
		t.Helper()
		cfg.Imports = wloop.StdImports().Merge(noHTTP)
		inst, err := wloop.New(context.Background(), wasm, cfg)
		if err == nil {
			_ = inst.Close(context.Background())
			t.Fatal("expected an error")
		}
		var we *wloop.Error
		ok(t, errors.As(err, &we), err)
		return we
	}
	wantErr(t, newErr(wloop.Config{}), wloop.CategoryNotFound, `wasi_snapshot_preview1\.\* \(WASI is off: set Config\.WASI\)`)
	wantErr(t, newErr(wloop.Config{WASI: &wloop.WASIConfig{}, RawImports: map[string]map[string]any{
		"wasi_snapshot_preview1": {"sched_yield": func() int32 { return 0 }},
	}}), wloop.CategoryInvalidArgument, `not both`)
	wantErr(t, newErr(wloop.Config{WASI: &wloop.WASIConfig{Env: map[string]string{"A=B": "c"}}}), wloop.CategoryInvalidArgument, `WASI\.Env`)
	wantErr(t, newErr(wloop.Config{WASI: &wloop.WASIConfig{Args: []string{"a\x00b"}}}), wloop.CategoryInvalidArgument, `WASI\.Args`)
}

func TestWASIProcExit(t *testing.T) {
	inst, _ := newJS(t, "wasm32-wasip1", wloop.Config{})
	wantErr(t, callErr(t, inst, "wasi_exit", uint32(3)), wloop.CategoryTrap, `proc_exit\(3\)`)
	ok(t, inst.Poisoned() != nil, "proc_exit poisons the instance")
}

// The wasm32-unknown-unknown build has no WASI: rquickjs' shim imports env.__rquickjs_host_now_us() -> f64.
func TestRawImportsQuickJS(t *testing.T) {
	inst, _ := newJS(t, "wasm32-unknown-unknown", wloop.Config{RawImports: map[string]map[string]any{
		"env": {"__rquickjs_host_now_us": func() float64 { return 1234567890123000 }},
	}})
	eq(t, call(t, inst, "ctor_runs"), uint32(1))
	eq(t, call(t, inst, "js_eval", "Date.now()"), "1234567890123")
	eq(t, call(t, inst, "js_eval", "[1, 2, 3].map(x => x * wloop.randomBytes(1).length)"), "[1,2,3]")
}

func TestRawImportsErrors(t *testing.T) {
	wasm := readTargetWasm(t, "wasm32-unknown-unknown", "wloop_conformance_js.wasm")
	imports := wloop.StdImports().Merge(noHTTP)
	newErr := func(cfg wloop.Config) *wloop.Error {
		t.Helper()
		cfg.Imports = imports
		inst, err := wloop.New(context.Background(), wasm, cfg)
		if err == nil {
			_ = inst.Close(context.Background())
			t.Fatal("expected an error")
		}
		var we *wloop.Error
		ok(t, errors.As(err, &we), err)
		return we
	}
	wantErr(t, newErr(wloop.Config{}), wloop.CategoryNotFound, `missing imports: env\.__rquickjs_host_now_us`)
	wantErr(t, newErr(wloop.Config{RawImports: map[string]map[string]any{"env": {}}}),
		wloop.CategoryNotFound, `env\.__rquickjs_host_now_us \(RawImports\)`)
	wantErr(t, newErr(wloop.Config{RawImports: map[string]map[string]any{"env": {"__rquickjs_host_now_us": func() int32 { return 0 }}}}),
		wloop.CategoryTrap, `__rquickjs_host_now_us`)
	wantErr(t, newErr(wloop.Config{RawImports: map[string]map[string]any{"wloop": {}}}),
		wloop.CategoryInvalidArgument, `"wloop"`)

	// A module in RawImports replaces the built-in WASI entirely.
	wasi := readTargetWasm(t, "wasm32-wasip1", "wloop_conformance_js.wasm")
	_, err := wloop.New(context.Background(), wasi, wloop.Config{Imports: imports, RawImports: map[string]map[string]any{
		"wasi_snapshot_preview1": {"sched_yield": func() int32 { return 0 }},
	}})
	var we *wloop.Error
	ok(t, errors.As(err, &we), err)
	wantErr(t, we, wloop.CategoryNotFound, `wasi_snapshot_preview1\.fd_write \(RawImports\)`)
}
