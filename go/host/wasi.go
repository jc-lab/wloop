// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

import (
	"bytes"
	"crypto/rand"
	"errors"
	"fmt"
	"io"
	"maps"
	"slices"
	"strings"
	"sync"

	"github.com/tetratelabs/wazero"
	"github.com/tetratelabs/wazero/sys"
)

// WASI preview 1 for wasm32-wasip1 guests (spec/ABI.md Appendix E).
//
// WASI is off unless Config.WASI is set (or Config.RawImports supplies wasi_snapshot_preview1 itself). When it is on
// and the guest imports wasi_snapshot_preview1, the Host instantiates wazero's implementation; each instance gets the
// arguments, environment and stdin of the WASIConfig, stdout/stderr lines sent to Config.Log (info/warn) unless
// writers are given, the system clocks, crypto/rand, and no files. WASIConfig.Configure can change any of that.
// proc_exit ends the instance as a trap.

const wasiModule = "wasi_snapshot_preview1"

// WASIConfig turns on WASI preview 1 for guests that import wasi_snapshot_preview1 (wasm32-wasip1). Every field is
// optional: &WASIConfig{} gives no arguments, no environment, an empty stdin, stdout/stderr to Config.Log, the
// system clocks, crypto/rand and no files. It applies to every instance of the module.
type WASIConfig struct {
	// Args are the command-line arguments (args_get). By convention the first one is the program name.
	Args []string
	// Env is the environment (environ_get), passed in key order.
	Env map[string]string
	// Stdin is what each instance reads from fd 0, from the start.
	Stdin []byte
	// Stdout and Stderr receive fd 1 and fd 2 as written. nil sends each line to Config.Log (info and warn).
	// One writer is shared by every instance of the module.
	Stdout, Stderr io.Writer
	// Configure, if set, adjusts each instance's wazero.ModuleConfig after the settings above: for example
	// WithFSConfig to give the guest files, WithStdin for a stream, or WithWalltime/WithRandSource for fixed values.
	Configure func(wazero.ModuleConfig) wazero.ModuleConfig
}

func (w *WASIConfig) validate() error {
	for _, a := range w.Args {
		if strings.IndexByte(a, 0) >= 0 {
			return invalidArg("WASI.Args: %q contains NUL", a)
		}
	}
	for k, v := range w.Env {
		if k == "" || strings.ContainsAny(k, "=\x00") || strings.IndexByte(v, 0) >= 0 {
			return invalidArg("WASI.Env: invalid entry %q=%q", k, v)
		}
	}
	return nil
}

// wasiModuleConfig sets up WASI for one instance. The settings are inert for guests that do not import WASI.
func wasiModuleConfig(cfg wazero.ModuleConfig, w *WASIConfig, stdout, stderr *logWriter) wazero.ModuleConfig {
	if w == nil {
		return cfg
	}
	cfg = cfg.WithArgs(w.Args...).WithStdin(bytes.NewReader(w.Stdin)).
		WithStdout(writerOr(w.Stdout, stdout)).WithStderr(writerOr(w.Stderr, stderr)).
		WithRandSource(rand.Reader).
		WithSysWalltime().WithSysNanotime().WithSysNanosleep()
	for _, k := range slices.Sorted(maps.Keys(w.Env)) {
		cfg = cfg.WithEnv(k, w.Env[k])
	}
	if w.Configure != nil {
		cfg = w.Configure(cfg)
	}
	return cfg
}

func writerOr(w io.Writer, log *logWriter) io.Writer {
	if w != nil {
		return w
	}
	return log
}

// maxLogLine is the longest partial line kept before it is logged without a newline.
const maxLogLine = 64 * 1024

// logWriter turns fd_write output into Log lines: one call per '\n'-terminated line (without the '\n').
type logWriter struct {
	mu    sync.Mutex
	level LogLevel
	log   func(LogLevel, string)
	buf   []byte
}

func (w *logWriter) Write(p []byte) (int, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.buf = append(w.buf, p...)
	for {
		k := bytes.IndexByte(w.buf, '\n')
		if k < 0 {
			break
		}
		w.log(w.level, string(w.buf[:k]))
		w.buf = w.buf[k+1:]
	}
	if len(w.buf) >= maxLogLine {
		w.flushLocked()
	}
	return len(p), nil
}

// flush logs a pending partial line (at Close).
func (w *logWriter) flush() {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.flushLocked()
}

func (w *logWriter) flushLocked() {
	if len(w.buf) > 0 {
		w.log(w.level, string(w.buf))
		w.buf = nil
	}
}

// procExitMessage describes a proc_exit unwinding, or returns "" if cause is something else.
func procExitMessage(cause error) string {
	var ee *sys.ExitError
	if errors.As(cause, &ee) {
		return fmt.Sprintf("guest called proc_exit(%d)", ee.ExitCode())
	}
	return ""
}
