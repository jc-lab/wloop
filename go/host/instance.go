// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"runtime"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/tetratelabs/wazero"
	"github.com/tetratelabs/wazero/api"
)

// Instance is a single guest instance.
//
// Guest code runs only on the instance's single loop goroutine (spec chapter 9). Public methods are
// safe to call from any goroutine; requests are forwarded to the loop. When several goroutines Call concurrently,
// the async exports progress concurrently inside the Guest.
type Instance struct {
	module     *Module
	ownsModule bool
	mod        api.Module
	mem        api.Memory
	pages      *PageManager
	ctx        context.Context // carries instance values; cancelled on Close
	cancelCtx  context.CancelFunc
	core       map[string]*guestFn
	exports    map[string]*guestFn
	start      time.Time
	stdout     *logWriter // WASI fd 1
	stderr     *logWriter // WASI fd 2

	q         eventQueue
	done      chan struct{}
	closeOnce sync.Once
	loopGID   atomic.Uint64
	inGuest   atomic.Bool

	// ---- below: loop goroutine only ----
	depth        int
	poisoned     *Error
	closed       bool
	abortMessage *string
	guestPending map[tv]*waiter // Guest promises whose results the Host is waiting for
	hostOps      map[tv]func()  // Host operations the Guest is waiting on → cancel func
	completions  []completion   // Host operations finished but not yet delivered to the Guest
	settled      []tv           // Guest promises reported via promise_settled during poll
	cancels      []tv           // Guest promises to wloop_cancel in the next pump
	nextHostID   uint32
	needPoll     bool
}

type completion struct {
	promise tv
	value   any
	err     error
}

type result struct {
	value any
	err   error
}

// waiter holds the result slot for one Call.
type waiter struct {
	ch       chan result
	promise  tv
	finished bool
}

func (w *waiter) finish(v any, err error) {
	if w.finished {
		return
	}
	w.finished = true
	w.ch <- result{v, err}
}

// ErrClosed is the error for using a closed instance.
var ErrClosed = &Error{Category: CategoryCancelled, Message: "wloop: instance is closed"}

const (
	cellResolved = 1
	cellRejected = 2
	pollYield    = 1
)

// Instantiate creates a new instance.
func (m *Module) Instantiate(ctx context.Context) (*Instance, error) {
	i := &Instance{
		module:       m,
		core:         map[string]*guestFn{},
		exports:      map[string]*guestFn{},
		start:        time.Now(),
		done:         make(chan struct{}),
		guestPending: map[tv]*waiter{},
		hostOps:      map[tv]func(){},
		nextHostID:   1,
	}
	i.q.init()
	i.ctx, i.cancelCtx = context.WithCancel(context.WithValue(context.Background(), instKey{}, i))
	i.stdout = &logWriter{level: 2, log: m.cfg.Log} // info
	i.stderr = &logWriter{level: 3, log: m.cfg.Log} // warn

	// There is no loop yet during instantiation: this goroutine runs the Guest.
	i.loopGID.Store(goid())
	mc := wasiModuleConfig(wazero.NewModuleConfig().WithName("").WithStartFunctions(), m.cfg.WASI, i.stdout, i.stderr)
	mod, err := m.runtime.InstantiateModule(i.ctx, m.compiled, mc)
	if err != nil {
		i.cancelCtx()
		return nil, &Error{Category: CategoryTrap, Message: "instantiate: " + err.Error(), Cause: err}
	}
	i.mod = mod
	i.mem = mod.ExportedMemory("memory")
	for _, n := range coreExports {
		i.core[n] = &guestFn{name: n, f: mod.ExportedFunction(n), mod: mod}
	}
	for n := range m.exports {
		i.exports[n] = &guestFn{name: n, f: mod.ExportedFunction(n), mod: mod}
	}
	fail := func(err error) (*Instance, error) {
		_ = mod.Close(ctx)
		i.cancelCtx()
		return nil, err
	}
	if i.pages, err = NewPageManager(wasmMemory{i.mem}, m.cfg.MaxPages); err != nil {
		return fail(invalidArg("%v", err))
	}
	stack := []uint64{0, 0, 0}
	// Reactor initialization (spec 4.1): static constructors, e.g. wasi-libc's, run before anything else.
	if f := mod.ExportedFunction("_initialize"); f != nil {
		i.core["_initialize"] = &guestFn{name: "_initialize", f: f, mod: mod}
		if err := i.guestCall("_initialize", stack); err != nil {
			return fail(err)
		}
	}
	if err := i.guestCall("wloop_abi_version", stack); err != nil {
		return fail(err)
	}
	if v := uint32(stack[0]); v != ABIVersion {
		return fail(NewError(CategoryNotFound, 0, "guest ABI version %d is not supported (host: %d)", v, ABIVersion))
	}
	if err := i.guestCall("wloop_init", stack); err != nil {
		return fail(err)
	}
	if _, err := i.takeResult(tv(stack[0])); err != nil {
		return fail(err)
	}

	go i.loop()
	return i, nil
}

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

// Call invokes an export and waits for the result. Works for both sync and async exports.
//
// If the Guest returns an ERROR, an *Error is returned. If ctx ends, the Guest task is cancelled and
// a CANCELLED error (TIMEOUT if the deadline passed) is returned.
func (i *Instance) Call(ctx context.Context, name string, args ...any) (any, error) {
	if ctx.Err() != nil {
		return nil, ctxError(ctx)
	}
	if err := i.checkReentrant(name); err != nil {
		return nil, err
	}
	w := &waiter{ch: make(chan result, 1)}
	if !i.q.push(func() { i.startCall(w, name, args) }) {
		return nil, ErrClosed
	}
	select {
	case r := <-w.ch:
		return r.value, r.err
	case <-ctx.Done():
		err := ctxError(ctx)
		i.q.push(func() { i.abandon(w, err) })
		r := <-w.ch // the result if already finished, otherwise the cancellation error
		return r.value, r.err
	}
}

// Stats returns the page manager statistics.
func (i *Instance) Stats() PageStats {
	var s PageStats
	i.do(func() { s = i.pages.Stats() })
	return s
}

// FreeRuns returns the page manager's list of free runs.
func (i *Instance) FreeRuns() []Run {
	var r []Run
	i.do(func() { r = i.pages.FreeRuns() })
	return r
}

// Pending is the number of in-flight async operations: (Guest promises the Host waits on, Host operations the Guest waits on).
func (i *Instance) Pending() (guestPromises, hostOps int) {
	i.do(func() { guestPromises, hostOps = len(i.guestPending), len(i.hostOps) })
	return
}

// Poisoned returns the error if the instance is unusable after a trap.
func (i *Instance) Poisoned() error {
	var err error
	i.do(func() {
		if i.poisoned != nil {
			err = i.poisoned
		}
	})
	return err
}

// MemorySize is the current wasm memory size in bytes.
func (i *Instance) MemorySize() uint32 {
	var n uint32
	i.do(func() { n = i.mem.Size() })
	return n
}

// Module is this instance's module.
func (i *Instance) Module() *Module { return i.module }

// Close ends all pending calls with ErrClosed and closes the instance.
func (i *Instance) Close(ctx context.Context) error {
	var err error
	i.closeOnce.Do(func() {
		i.q.push(func() { i.shutdown(ErrClosed) })
		i.q.close()
		<-i.done
		i.cancelCtx()
		i.stdout.flush()
		i.stderr.flush()
		err = i.mod.Close(ctx)
		if i.ownsModule {
			err = errors.Join(err, i.module.Close(ctx))
		}
	})
	return err
}

// do runs f on the loop and waits. After close, it runs immediately (state no longer changes).
func (i *Instance) do(f func()) {
	if i.inGuest.Load() && goid() == i.loopGID.Load() {
		f() // called from inside a Host function: already on the loop
		return
	}
	ch := make(chan struct{})
	if !i.q.push(func() { f(); close(ch) }) {
		<-i.done
		f()
		return
	}
	<-ch
}

func (i *Instance) checkReentrant(name string) error {
	if i.inGuest.Load() && goid() == i.loopGID.Load() {
		return invalidArg("re-entrant call to %q while the guest is running (spec R1)", name)
	}
	return nil
}

// ---------------------------------------------------------------------------
// Loop (spec 6.4): wakes only when there are events, and polls the Guest only when needed.
// ---------------------------------------------------------------------------

func (i *Instance) loop() {
	defer close(i.done)
	i.loopGID.Store(goid())
	for {
		evs, open := i.q.take(!i.needPoll)
		for _, ev := range evs {
			ev()
		}
		if !open && len(evs) == 0 {
			return
		}
		if i.needPoll {
			i.pump()
		}
	}
}

func (i *Instance) usable() error {
	if i.poisoned != nil {
		return &Error{Category: CategoryTrap, Message: fmt.Sprintf("instance is poisoned (%s)", i.poisoned.Message), Cause: i.poisoned}
	}
	if i.closed {
		return ErrClosed
	}
	return nil
}

func (i *Instance) startCall(w *waiter, name string, args []any) {
	if err := i.usable(); err != nil {
		w.finish(nil, err)
		return
	}
	fn := i.exports[name]
	if fn == nil {
		w.finish(nil, NewError(CategoryNotFound, 0, "export %q not found", name))
		return
	}
	arity := i.module.exports[name]
	if len(args) != arity {
		w.finish(nil, invalidArg("export %q takes %d argument(s), got %d", name, arity, len(args)))
		return
	}
	stack := make([]uint64, max(arity, 1))
	for k, a := range args {
		t, err := encode(i, a)
		if err != nil {
			for _, s := range stack[:k] {
				_ = i.freeTv(tv(s))
			}
			if e, ok := err.(*Error); ok && e.Category == CategoryInvalidArgument {
				err = invalidArg("export %q argument %d: %s", name, k, e.Message)
			}
			w.finish(nil, err)
			return
		}
		stack[k] = uint64(t)
	}
	i.needPoll = true // a background task may have been spawned
	if err := i.guestCall(name, stack); err != nil {
		w.finish(nil, err)
		return
	}
	t := tv(stack[0])
	if t.kind() == KindPromiseG {
		w.promise = t
		i.guestPending[t] = w
		return
	}
	v, err := i.takeResult(t)
	w.finish(v, err)
}

// abandon: the caller stopped waiting.
func (i *Instance) abandon(w *waiter, err error) {
	if w.finished {
		return
	}
	if w.promise != 0 && i.guestPending[w.promise] == w {
		delete(i.guestPending, w.promise)
		i.cancels = append(i.cancels, w.promise)
		i.needPoll = true
	}
	w.finish(nil, err)
}

// takeResult decodes and frees an OWNED TV. Returns an ERROR as an error.
func (i *Instance) takeResult(t tv) (any, error) {
	v, err := decode(i, t)
	if t.owned() {
		if ferr := i.freeTv(t); ferr != nil {
			return nil, ferr
		}
	}
	if err != nil {
		return nil, err
	}
	if e, ok := v.(*Error); ok {
		return nil, e
	}
	return v, nil
}

func (i *Instance) pump() {
	i.needPoll = false
	if i.usable() != nil {
		return
	}
	stack := make([]uint64, 3)
	for len(i.cancels) > 0 {
		p := i.cancels[0]
		i.cancels = i.cancels[1:]
		stack[0] = uint64(p)
		if i.guestCall("wloop_cancel", stack) != nil {
			return
		}
	}
	if i.deliverCompletions() != nil {
		return
	}
	stack[0] = uint64(i.module.cfg.PollBudget)
	if i.guestCall("wloop_poll", stack) != nil {
		return
	}
	status := uint32(stack[0])
	if i.drainSettled() != nil {
		return
	}
	if status == pollYield || len(i.completions) > 0 || len(i.cancels) > 0 {
		i.needPoll = true // handle other events first, then poll again
		return
	}
	i.checkDeadlock()
}

func (i *Instance) deliverCompletions() error {
	batch := i.completions
	if len(batch) == 0 {
		return nil
	}
	i.completions = nil
	pairs := make([][2]uint64, len(batch))
	for k, c := range batch {
		pairs[k][0] = uint64(c.promise)
		if c.err != nil {
			pairs[k][1] = uint64(encodeHostError(i, c.err))
		} else if t, err := encode(i, c.value); err != nil {
			pairs[k][1] = uint64(encodeHostError(i, err))
		} else {
			pairs[k][1] = uint64(t)
		}
		if i.poisoned != nil {
			return i.poisoned
		}
	}
	stack := make([]uint64, 3)
	resolveEach := func() error {
		for _, p := range pairs {
			stack[0], stack[1] = p[0], p[1]
			if err := i.guestCall("wloop_resolve", stack); err != nil {
				return err
			}
		}
		return nil
	}
	if len(pairs) == 1 {
		return resolveEach()
	}
	arr, err := i.alloc(uint32(len(pairs))*16, 8)
	if err != nil {
		if i.poisoned != nil {
			return i.poisoned
		}
		return resolveEach()
	}
	b := i.bytes()
	for k, p := range pairs {
		le.PutUint64(b[arr+uint32(k)*16:], p[0])
		le.PutUint64(b[arr+uint32(k)*16+8:], p[1])
	}
	stack[0], stack[1] = uint64(arr), uint64(len(pairs))
	return i.guestCall("wloop_resolve_batch", stack)
}

// drainSettled fetches results of Guest promises settled during poll and delivers them to callers.
func (i *Instance) drainSettled() error {
	stack := make([]uint64, 3)
	for len(i.settled) > 0 {
		p := i.settled[0]
		i.settled = i.settled[1:]
		w := i.guestPending[p]
		if w == nil {
			// the waiter already cancelled: drop the result and return the cell.
			stack[0] = uint64(p)
			if err := i.guestCall("wloop_cancel", stack); err != nil {
				return err
			}
			continue
		}
		delete(i.guestPending, p)
		cell := p.payload()
		if err := checkRange(i, cell, 16); err != nil {
			w.finish(nil, err)
			continue
		}
		b := i.bytes()
		state := b[cell]
		res := tv(le.Uint64(b[cell+8:]))
		if state != cellResolved && state != cellRejected {
			w.finish(nil, NewError(CategoryTrap, 0, "promise settled with unexpected state %d", state))
			continue
		}
		v, err := i.takeResult(res)
		stack[0] = uint64(p)
		if rerr := i.guestCall("wloop_promise_release", stack); rerr != nil {
			w.finish(nil, rerr)
			return rerr
		}
		w.finish(v, err)
	}
	return nil
}

func (i *Instance) checkDeadlock() {
	if i.module.cfg.DisableDeadlockDetection || len(i.guestPending) == 0 || len(i.hostOps) > 0 {
		return
	}
	err := NewError(CategoryDeadlock, 0, "guest is waiting but no host operation is pending")
	stack := make([]uint64, 3)
	for p, w := range i.guestPending {
		delete(i.guestPending, p)
		stack[0] = uint64(p)
		if i.guestCall("wloop_cancel", stack) != nil {
			return
		}
		w.finish(nil, err)
	}
}

// complete: Host operation finished → delivered to the Guest in the next pump.
func (i *Instance) complete(p tv, v any, err error) {
	if _, ok := i.hostOps[p]; !ok {
		return // the Guest already cancelled
	}
	delete(i.hostOps, p)
	if i.usable() != nil {
		return
	}
	i.completions = append(i.completions, completion{p, v, err})
	i.needPoll = true
}

// startHostOp registers a new Host promise and builds a PROMISE_H TV.
func (i *Instance) startHostOp(cancel func()) tv {
	id := i.nextHostID
	if i.nextHostID == 0xffffffff {
		i.nextHostID = 1
	} else {
		i.nextHostID++
	}
	t := makeTv(KindPromiseH, 0, 1, id)
	i.hostOps[t] = cancel
	return t
}

// startAsync runs an async Host operation on a goroutine.
func (i *Instance) startAsync(module, name string, fn Async) tv {
	ctx, cancel := context.WithCancelCause(i.ctx)
	t := i.startHostOp(func() {
		cancel(NewError(CategoryCancelled, 0, "%s.%s cancelled by guest", module, name))
	})
	go func() {
		defer cancel(nil)
		v, err := runAsync(ctx, fn)
		i.q.push(func() { i.complete(t, v, err) })
	}()
	return t
}

func runAsync(ctx context.Context, fn Async) (v any, err error) {
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("panic: %v", r)
		}
	}()
	return fn(ctx)
}

// shutdown: trap or Close. Fails all pending calls and cancels Host operations.
func (i *Instance) shutdown(err *Error) {
	if err == ErrClosed {
		i.closed = true
	} else if i.poisoned == nil {
		i.poisoned = err
	}
	for p, w := range i.guestPending {
		delete(i.guestPending, p)
		w.finish(nil, err)
	}
	for p, cancel := range i.hostOps {
		delete(i.hostOps, p)
		cancel()
	}
	i.completions, i.settled, i.cancels = nil, nil, nil
	i.needPoll = false
}

// ---------------------------------------------------------------------------
// Guest execution
// ---------------------------------------------------------------------------

// guestFn returns an export. To avoid reentrantly calling the same api.Function, a fresh one is fetched if it is in use.
type guestFn struct {
	name string
	f    api.Function
	mod  api.Module
	busy bool
}

// guestCall runs Guest code. On a trap or a fatal Host-side error, the instance is marked poisoned.
func (i *Instance) guestCall(name string, stack []uint64) error {
	if err := i.usable(); err != nil {
		return err
	}
	g := i.core[name]
	if g == nil {
		g = i.exports[name]
	}
	f := g.f
	if g.busy {
		f = g.mod.ExportedFunction(name)
	} else {
		g.busy = true
		defer func() { g.busy = false }()
	}
	i.depth++
	i.inGuest.Store(true)
	err := f.CallWithStack(i.ctx, stack)
	i.depth--
	i.inGuest.Store(i.depth > 0)
	if err != nil {
		return i.poison(err)
	}
	return nil
}

func (i *Instance) poison(cause error) *Error {
	if i.poisoned != nil {
		return i.poisoned
	}
	var msg string
	var pe *PageError
	switch {
	case i.abortMessage != nil:
		msg = "guest panicked: " + *i.abortMessage
	case errors.As(cause, &pe):
		msg = "guest violated the page protocol: " + pe.Error()
	case procExitMessage(cause) != "":
		msg = procExitMessage(cause)
	default:
		msg = "guest trapped: " + firstLine(cause.Error())
	}
	err := &Error{Category: CategoryTrap, Message: msg, Cause: cause}
	i.shutdown(err)
	return err
}

func firstLine(s string) string {
	if k := bytes.IndexByte([]byte(s), '\n'); k >= 0 {
		return s[:k]
	}
	return s
}

// ---------------------------------------------------------------------------
// Import implementations (called on the loop goroutine while the Guest is running)
// ---------------------------------------------------------------------------

func (i *Instance) coreImport(name string, stack []uint64) {
	switch name {
	case "page_alloc":
		addr, err := i.pages.Alloc(uint32(stack[0]), uint32(stack[1]))
		if err != nil {
			panic(err) // Guest trap
		}
		stack[0] = uint64(addr)
	case "page_free":
		if err := i.pages.Free(uint32(stack[0]), uint32(stack[1])); err != nil {
			panic(err)
		}
	case "log":
		level := min(max(int32(stack[0]), 0), 4)
		i.module.cfg.Log(LogLevel(level), i.borrowedString(tv(stack[1])))
	case "abort":
		msg := i.borrowedString(tv(stack[0]))
		i.abortMessage = &msg
	case "promise_settled":
		i.settled = append(i.settled, tv(stack[0]))
	case "cancel":
		p := tv(stack[0])
		if cancel, ok := i.hostOps[p]; ok {
			delete(i.hostOps, p)
			cancel()
		}
	case "timer":
		var tm *time.Timer
		t := i.startHostOp(func() { tm.Stop() })
		tm = time.AfterFunc(time.Duration(uint32(stack[0]))*time.Millisecond, func() {
			i.q.push(func() { i.complete(t, nil, nil) })
		})
		stack[0] = uint64(t)
	case "now":
		stack[0] = uint64(time.Since(i.start).Milliseconds())
	}
}

// callImport wraps a user Host function with the TV ABI. Arguments are borrowed TVs.
func (i *Instance) callImport(module, name string, impl HostFunc, raw []uint64) (out tv) {
	defer func() {
		// if a nested Guest call (allocation etc.) trapped, Guest execution must not continue: unwind with a panic.
		if i.poisoned != nil {
			panic(i.poisoned)
		}
	}()
	args := make([]any, len(raw))
	for k, r := range raw {
		v, err := decode(i, tv(r))
		if err != nil {
			return encodeHostError(i, err)
		}
		args[k] = v
	}
	call := &HostCall{Module: module, Name: name, Instance: i, ctx: i.ctx}
	v, err := safeHostCall(impl, call, args)
	if err != nil {
		return encodeHostError(i, err)
	}
	if fn, ok := v.(Async); ok {
		return i.startAsync(module, name, fn)
	}
	t, err := encode(i, v)
	if err != nil {
		return encodeHostError(i, err)
	}
	return t
}

func safeHostCall(impl HostFunc, call *HostCall, args []any) (v any, err error) {
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("panic in %s.%s: %v", call.Module, call.Name, r)
		}
	}()
	return impl(call, args)
}

func (i *Instance) borrowedString(t tv) string {
	v, err := decode(i, t)
	if err != nil {
		return "<undecodable message>"
	}
	if s, ok := v.(string); ok {
		return s
	}
	return fmt.Sprint(v)
}

// ---------------------------------------------------------------------------
// guestMem implementation
// ---------------------------------------------------------------------------

func (i *Instance) bytes() []byte {
	b, _ := i.mem.Read(0, i.mem.Size())
	return b
}

func (i *Instance) alloc(size, align uint32) (uint32, error) {
	stack := []uint64{uint64(size), uint64(align)}
	if err := i.guestCall("wloop_alloc", stack); err != nil {
		return 0, err
	}
	p := uint32(stack[0])
	if p == 0 && size != 0 {
		return 0, NewError(CategoryOOM, 0, "guest allocation of %d bytes failed", size)
	}
	return p, nil
}

func (i *Instance) free(ptr, size, align uint32) error {
	return i.guestCall("wloop_free", []uint64{uint64(ptr), uint64(size), uint64(align)})
}

func (i *Instance) freeTv(t tv) error {
	return i.guestCall("wloop_free_tv", []uint64{uint64(t)})
}

// wasmMemory adapts api.Memory to GrowableMemory.
type wasmMemory struct{ m api.Memory }

func (w wasmMemory) Pages() uint32 { return w.m.Size() / PageSize }
func (w wasmMemory) Grow(d uint32) bool {
	_, ok := w.m.Grow(d)
	return ok
}

// ---------------------------------------------------------------------------
// Event queue: unbounded FIFO. push never blocks (so Host operation goroutines never block the loop).
// ---------------------------------------------------------------------------

type eventQueue struct {
	mu     sync.Mutex
	items  []func()
	closed bool
	wake   chan struct{}
}

func (q *eventQueue) init() { q.wake = make(chan struct{}, 1) }

func (q *eventQueue) push(f func()) bool {
	q.mu.Lock()
	if q.closed {
		q.mu.Unlock()
		return false
	}
	q.items = append(q.items, f)
	q.mu.Unlock()
	select {
	case q.wake <- struct{}{}:
	default:
	}
	return true
}

func (q *eventQueue) close() {
	q.mu.Lock()
	q.closed = true
	q.mu.Unlock()
	select {
	case q.wake <- struct{}{}:
	default:
	}
}

// take removes all queued events. If block is set, waits until at least one arrives or the queue is closed.
func (q *eventQueue) take(block bool) ([]func(), bool) {
	for {
		q.mu.Lock()
		items, closed := q.items, q.closed
		q.items = nil
		q.mu.Unlock()
		if len(items) > 0 || closed || !block {
			return items, !closed
		}
		<-q.wake
	}
}

// goid is the current goroutine id (used only for reentrancy detection).
func goid() uint64 {
	var buf [64]byte
	b := buf[:runtime.Stack(buf[:], false)]
	b = bytes.TrimPrefix(b, []byte("goroutine "))
	if k := bytes.IndexByte(b, ' '); k > 0 {
		id, _ := strconv.ParseUint(string(b[:k]), 10, 64)
		return id
	}
	return 0
}
