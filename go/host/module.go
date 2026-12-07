// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

import (
	"context"
	"fmt"
	"log"
	"slices"
	"strings"

	"github.com/tetratelabs/wazero"
	"github.com/tetratelabs/wazero/api"
	"github.com/tetratelabs/wazero/imports/wasi_snapshot_preview1"
)

// HostCall describes a Host function call.
type HostCall struct {
	Module   string
	Name     string
	Instance *Instance
	ctx      context.Context
}

// Context is a context cancelled when the instance closes. Async functions (Async) receive their own ctx.
func (c *HostCall) Context() context.Context { return c.ctx }

// HostFunc is a Host function imported by the Guest. Arguments are decoded values (see codec.go).
//
// Returning a value completes synchronously; returning Async makes it asynchronous (PROMISE_H). An error becomes a HOST error
// (its category if *Error, CANCELLED/TIMEOUT for context errors). Runs on the loop goroutine.
// Wrap typed Go functions with Func / AsyncFunc.
type HostFunc func(call *HostCall, args []any) (any, error)

// Async is an asynchronous Host operation. It runs on a new goroutine, and ctx is cancelled once the Guest no longer waits for the result.
type Async func(ctx context.Context) (any, error)

// Imports is { module: { function: implementation } }.
type Imports map[string]map[string]HostFunc

// Merge combines several Imports into one.
func (im Imports) Merge(others ...Imports) Imports {
	out := Imports{}
	for _, src := range append([]Imports{im}, others...) {
		for mod, fns := range src {
			if out[mod] == nil {
				out[mod] = map[string]HostFunc{}
			}
			for n, f := range fns {
				out[mod][n] = f
			}
		}
	}
	return out
}

// LogLevel is the Guest log level (0 trace … 4 error).
type LogLevel int

var logLevelNames = [...]string{"trace", "debug", "info", "warn", "error"}

func (l LogLevel) String() string {
	if l >= 0 && int(l) < len(logLevelNames) {
		return logLevelNames[l]
	}
	return fmt.Sprintf("level(%d)", int(l))
}

// Config is the module configuration. It applies to every instance of that module.
type Config struct {
	// Imports are the user import implementations.
	Imports Imports
	// MaxPages is the maximum number of pages an instance may use (default 16384 = 1 GiB).
	MaxPages uint32
	// Log is the Guest log handler. Defaults to the standard log package.
	Log func(level LogLevel, message string)
	// PollBudget is the maximum number of tasks run per wloop_poll (default 64).
	PollBudget uint32
	// DisableDeadlockDetection: do not fail calls that can never finish with DEADLOCK (spec 6.4).
	// Enable it if your design has an export that is woken only by another export call.
	DisableDeadlockDetection bool
	// RuntimeConfig is the wazero configuration (default: wazero.NewRuntimeConfig()).
	RuntimeConfig wazero.RuntimeConfig
	// RawImports are imports handed to wazero as they are, outside the TV ABI: { module: { function: Go func } }.
	// Each value goes to wazero's HostFunctionBuilder.WithFunc, so it is any Go func whose parameters and results
	// are wasm values (uint32, int32, uint64, int64, float32, float64), optionally taking a context.Context and an
	// api.Module (for memory access) first. Use them for imports a guest's C code declares itself, for example
	// rquickjs' env.__rquickjs_host_now_us() -> f64 on wasm32-unknown-unknown.
	//
	// A module named here is supplied entirely by RawImports and replaces any module of the same name in Imports;
	// supplying wasi_snapshot_preview1 here implements WASI yourself (leave WASI nil then). The runtime module
	// "wloop" cannot be replaced. Signatures are checked when the guest is instantiated.
	RawImports map[string]map[string]any
	// WASI turns on the built-in WASI preview 1 for guests that import wasi_snapshot_preview1 (wasm32-wasip1).
	// nil leaves it off, and such a guest then fails with NOT_FOUND. See WASIConfig.
	WASI *WASIConfig
}

func defaultLog(level LogLevel, msg string) { log.Printf("[wloop:%s] %s", level, msg) }

// Module is a compiled guest module. It can create many instances.
type Module struct {
	cfg      Config
	runtime  wazero.Runtime
	compiled wazero.CompiledModule
	exports  map[string]int // user export → arity
}

var coreImports = []string{"page_alloc", "page_free", "log", "abort", "promise_settled", "cancel", "timer", "now"}

var coreExports = []string{
	"wloop_abi_version", "wloop_init", "wloop_alloc", "wloop_free", "wloop_free_tv",
	"wloop_poll", "wloop_resolve", "wloop_resolve_batch", "wloop_cancel", "wloop_promise_release",
}

// Compile compiles wasm bytes and links the imports.
func Compile(ctx context.Context, wasm []byte, cfg Config) (*Module, error) {
	if cfg.PollBudget == 0 {
		cfg.PollBudget = 64
	}
	if cfg.Log == nil {
		cfg.Log = defaultLog
	}
	rc := cfg.RuntimeConfig
	if rc == nil {
		rc = wazero.NewRuntimeConfig()
	}
	r := wazero.NewRuntimeWithConfig(ctx, rc)
	m := &Module{cfg: cfg, runtime: r, exports: map[string]int{}}
	if err := m.setup(ctx, wasm); err != nil {
		_ = r.Close(ctx)
		return nil, err
	}
	return m, nil
}

func (m *Module) setup(ctx context.Context, wasm []byte) error {
	compiled, err := m.runtime.CompileModule(ctx, wasm)
	if err != nil {
		return &Error{Category: CategoryInvalidArgument, Message: "invalid wasm module: " + err.Error(), Cause: err}
	}
	m.compiled = compiled

	// check exports
	ex := compiled.ExportedFunctions()
	var missing []string
	for _, n := range coreExports {
		if _, ok := ex[n]; !ok {
			missing = append(missing, n)
		}
	}
	if len(missing) > 0 {
		return NewError(CategoryNotFound, 0, "guest does not export %s (is it built with the wloop crate?)", strings.Join(missing, ", "))
	}
	if _, ok := compiled.ExportedMemories()["memory"]; !ok {
		return NewError(CategoryNotFound, 0, `guest does not export "memory"`)
	}
	if _, ok := ex["_start"]; ok {
		return NewError(CategoryInvalidArgument, 0, "guest exports _start: WASI command modules are not supported, build a reactor (crate-type cdylib)")
	}
	if _, ok := m.cfg.RawImports["wloop"]; ok {
		return NewError(CategoryInvalidArgument, 0, `RawImports cannot replace the runtime module "wloop"`)
	}
	if _, ok := m.cfg.RawImports[wasiModule]; ok && m.cfg.WASI != nil {
		return invalidArg("set either WASI or RawImports[%q], not both", wasiModule)
	}
	if m.cfg.WASI != nil {
		if err := m.cfg.WASI.validate(); err != nil {
			return err
		}
	}
	for name, def := range ex {
		if strings.HasPrefix(name, "wloop_") || !allI64(def) {
			continue
		}
		m.exports[name] = len(def.ParamTypes())
	}

	// link imports: one host module per module
	byModule := map[string][]api.FunctionDefinition{}
	for _, def := range compiled.ImportedFunctions() {
		mod, _, _ := def.Import()
		byModule[mod] = append(byModule[mod], def)
	}
	missing = nil
	for mod, defs := range byModule {
		b := m.runtime.NewHostModuleBuilder(mod)
		if raw, ok := m.cfg.RawImports[mod]; ok {
			for _, def := range defs {
				_, name, _ := def.Import()
				if fn := raw[name]; fn != nil {
					b.NewFunctionBuilder().WithFunc(fn).Export(name)
				} else {
					missing = append(missing, mod+"."+name+" (RawImports)")
				}
			}
			if len(missing) == 0 {
				if _, err := b.Instantiate(ctx); err != nil {
					return invalidArg("RawImports[%q]: %v", mod, err)
				}
			}
			continue
		}
		if mod == wasiModule {
			if m.cfg.WASI == nil {
				missing = append(missing, wasiModule+".* (WASI is off: set Config.WASI)")
			} else if _, err := wasi_snapshot_preview1.Instantiate(ctx, m.runtime); err != nil {
				return err
			}
			continue
		}
		for _, def := range defs {
			_, name, _ := def.Import()
			if mod == "wloop" {
				if !slices.Contains(coreImports, name) {
					missing = append(missing, fmt.Sprintf("wloop.%s (unsupported runtime import; newer ABI?)", name))
					continue
				}
				b.NewFunctionBuilder().WithGoModuleFunction(coreImport(name), def.ParamTypes(), def.ResultTypes()).Export(name)
				continue
			}
			impl := m.cfg.Imports[mod][name]
			if impl == nil {
				missing = append(missing, mod+"."+name)
				continue
			}
			if !allI64(def) {
				return NewError(CategoryInvalidArgument, 0, "import %s.%s must take and return i64 values", mod, name)
			}
			b.NewFunctionBuilder().WithGoModuleFunction(userImport(mod, name, len(def.ParamTypes()), impl), def.ParamTypes(), def.ResultTypes()).Export(name)
		}
		if len(missing) == 0 {
			if _, err := b.Instantiate(ctx); err != nil {
				return err
			}
		}
	}
	if len(missing) > 0 {
		slices.Sort(missing)
		return NewError(CategoryNotFound, 0, "missing imports: %s", strings.Join(missing, ", "))
	}
	return nil
}

func allI64(def api.FunctionDefinition) bool {
	rs := def.ResultTypes()
	if len(rs) != 1 || rs[0] != api.ValueTypeI64 {
		return false
	}
	for _, p := range def.ParamTypes() {
		if p != api.ValueTypeI64 {
			return false
		}
	}
	return true
}

// ExportNames is the list of user export names.
func (m *Module) ExportNames() []string {
	names := make([]string, 0, len(m.exports))
	for n := range m.exports {
		names = append(names, n)
	}
	slices.Sort(names)
	return names
}

// Arity is the number of arguments of an export.
func (m *Module) Arity(name string) (int, bool) {
	n, ok := m.exports[name]
	return n, ok
}

// Close closes the runtime and all instances.
func (m *Module) Close(ctx context.Context) error {
	return m.runtime.Close(ctx)
}

// New does Compile + Instantiate in one step. Closing the instance also closes the module.
func New(ctx context.Context, wasm []byte, cfg Config) (*Instance, error) {
	m, err := Compile(ctx, wasm, cfg)
	if err != nil {
		return nil, err
	}
	inst, err := m.Instantiate(ctx)
	if err != nil {
		_ = m.Close(ctx)
		return nil, err
	}
	inst.ownsModule = true
	return inst, nil
}

// ---------------------------------------------------------------------------
// import → Instance dispatch. The ctx used for Guest calls carries the instance.
// ---------------------------------------------------------------------------

type instKey struct{}

func instanceFrom(ctx context.Context) *Instance {
	return ctx.Value(instKey{}).(*Instance)
}

func coreImport(name string) api.GoModuleFunc {
	return func(ctx context.Context, _ api.Module, stack []uint64) {
		instanceFrom(ctx).coreImport(name, stack)
	}
}

func userImport(mod, name string, nParams int, impl HostFunc) api.GoModuleFunc {
	return func(ctx context.Context, _ api.Module, stack []uint64) {
		i := instanceFrom(ctx)
		stack[0] = uint64(i.callImport(mod, name, impl, stack[:nParams]))
	}
}
