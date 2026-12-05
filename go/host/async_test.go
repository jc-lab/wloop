// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop_test

// Async conformance (spec/ABI.md chapter 6). Same as js/host/test/async.test.ts.

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"sync"
	"testing"
	"time"

	wloop "github.com/jc-lab/wloop/go/host"
)

// Whether [live tasks, ready tasks, host waits, outstanding cells] are all 0.
func assertQuiescent(t testing.TB, inst *wloop.Instance) {
	t.Helper()
	eq(t, call(t, inst, "rt_stats"), []any{uint32(0), uint32(0), uint32(0), uint32(0)}, "guest runtime should be idle")
	g, h := inst.Pending()
	eq(t, [2]int{g, h}, [2]int{0, 0}, "host pending")
}

// Cancelled Host operations may take a moment to clean up, so wait briefly.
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

func TestAsyncExports(t *testing.T) {
	t.Run("complete eagerly without a promise when nothing awaits", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		eq(t, call(t, inst, "ready_now", 21), int32(42))
		assertQuiescent(t, inst)
	})

	t.Run("sleep then return (timer import)", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		t0 := time.Now()
		eq(t, call(t, inst, "sleep_then", uint32(30), "done"), "done")
		ok(t, time.Since(t0) >= 25*time.Millisecond, time.Since(t0))
		assertQuiescent(t, inst)
	})

	t.Run("rejections carry guest errors", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		wantErr(t, callErr(t, inst, "async_fail", uint32(5), "nope"), wloop.CategoryGuest, "^nope$")
		assertQuiescent(t, inst)
	})

	t.Run("large values cross the async boundary", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		data := make([]byte, 200000)
		for k := range data {
			data[k] = byte(k)
		}
		ok(t, bytes.Equal(call(t, inst, "async_echo_bytes", uint32(5), data).([]byte), data))
	})

	t.Run("many concurrent exports on one instance (goroutines)", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		var wg sync.WaitGroup
		errs := make([]error, 200)
		for k := range 200 {
			wg.Add(1)
			go func() {
				defer wg.Done()
				v, err := inst.Call(context.Background(), "sleep_then", uint32(1+k%7), fmt.Sprintf("v%d", k))
				if err == nil && v != fmt.Sprintf("v%d", k) {
					err = fmt.Errorf("got %v", v)
				}
				errs[k] = err
			}()
		}
		wg.Wait()
		ok(t, errors.Join(errs...) == nil, errors.Join(errs...))
		assertQuiescent(t, inst)
	})
}

func TestAsyncHostImports(t *testing.T) {
	t.Run("Async → PROMISE_H → resolved in guest", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		eq(t, call(t, inst, "async_add_via_host", 20, 22), int32(42))
		assertQuiescent(t, inst)
	})

	t.Run("host error becomes Err in guest", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		eq(t, call(t, inst, "async_fail_via_host", "broken"), "caught HOST: broken")
	})

	t.Run("guest runs host calls concurrently", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		elapsed := call(t, inst, "parallel_sleeps", uint32(50), uint32(40)).(int64)
		ok(t, elapsed < 40*5, "50 sleeps of 40ms took", elapsed, "ms")
		eq(t, call(t, inst, "parallel_host_adds", uint32(100)), int64(2*99*100/2))
		assertQuiescent(t, inst)
	})

	t.Run("guest timeout cancels the host operation (ctx)", func(t *testing.T) {
		inst, p := load(t, loadOpts{})
		wantErr(t, callErr(t, inst, "slow_with_timeout", uint32(1000), uint32(20)), wloop.CategoryTimeout, "timed out after 20 ms")
		eventually(t, "slow aborted", func() bool { return p.slowAborted.Load() == 1 })
		eq(t, p.slowCalls.Load(), int32(1))
		assertQuiescent(t, inst)
		eq(t, call(t, inst, "slow_with_timeout", uint32(10), uint32(1000)), uint32(10))
		assertQuiescent(t, inst)
	})
}

func TestCancellation(t *testing.T) {
	t.Run("ctx cancel cancels the guest task and its host work", func(t *testing.T) {
		inst, p := load(t, loadOpts{})
		ctx, cancel := context.WithCancelCause(context.Background())
		go func() {
			time.Sleep(10 * time.Millisecond)
			cancel(errors.New("user gave up"))
		}()
		_, err := inst.Call(ctx, "slow_with_timeout", uint32(10000), uint32(20000))
		ok(t, errors.Is(err, wloop.ErrCancelled), err)
		ok(t, matches("user gave up", err.Error()), err)
		eventually(t, "slow aborted", func() bool { return p.slowAborted.Load() == 1 })
		assertQuiescent(t, inst)
	})

	t.Run("ctx deadline maps to TIMEOUT", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		ctx, cancel := context.WithTimeout(context.Background(), 20*time.Millisecond)
		defer cancel()
		_, err := inst.Call(ctx, "wait_never")
		ok(t, errors.Is(err, wloop.ErrTimeout), err)
		ok(t, errors.Is(err, context.DeadlineExceeded), "cause is kept", err)
		assertQuiescent(t, inst)
	})

	t.Run("an already cancelled ctx never calls the guest", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		_, err := inst.Call(ctx, "sleep_then", uint32(1), "x")
		ok(t, errors.Is(err, wloop.ErrCancelled), err)
		assertQuiescent(t, inst)
	})

	t.Run("waiting with no pending host work is a DEADLOCK", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		wantErr(t, callErr(t, inst, "wait_forever"), wloop.CategoryDeadlock, "")
		assertQuiescent(t, inst)
	})

	t.Run("deadlock detection can be disabled", func(t *testing.T) {
		inst, _ := load(t, loadOpts{noDeadlock: true})
		ctx, cancel := context.WithCancel(context.Background())
		done := make(chan error, 1)
		go func() {
			_, err := inst.Call(ctx, "wait_forever")
			done <- err
		}()
		eventually(t, "pending", func() bool { g, _ := inst.Pending(); return g == 1 })
		time.Sleep(10 * time.Millisecond)
		g, _ := inst.Pending()
		eq(t, g, 1)
		cancel()
		ok(t, errors.Is(<-done, wloop.ErrCancelled))
		assertQuiescent(t, inst)
	})

	t.Run("a panic in a task fails everything and poisons the instance", func(t *testing.T) {
		inst, p := load(t, loadOpts{})
		other := make(chan error, 1)
		go func() {
			_, err := inst.Call(context.Background(), "slow_with_timeout", uint32(10000), uint32(20000))
			other <- err
		}()
		eventually(t, "slow started", func() bool { return p.slowCalls.Load() == 1 })
		wantErr(t, callErr(t, inst, "panic_later", uint32(5)), wloop.CategoryTrap, "late panic")
		ok(t, errors.Is(<-other, wloop.ErrTrap))
		ok(t, inst.Poisoned() != nil)
		eventually(t, "host work cancelled on trap", func() bool { return p.slowAborted.Load() == 1 })
		wantErr(t, callErr(t, inst, "add", 1, 2), wloop.CategoryTrap, "poisoned")
	})

	t.Run("Close fails pending calls and cancels host work", func(t *testing.T) {
		inst, p := load(t, loadOpts{})
		done := make(chan error, 1)
		go func() {
			_, err := inst.Call(context.Background(), "slow_with_timeout", uint32(10000), uint32(20000))
			done <- err
		}()
		eventually(t, "slow started", func() bool { return p.slowCalls.Load() == 1 })
		ok(t, inst.Close(context.Background()) == nil)
		ok(t, errors.Is(<-done, wloop.ErrClosed))
		eventually(t, "slow aborted", func() bool { return p.slowAborted.Load() == 1 })
		_, err := inst.Call(context.Background(), "add", 1, 2)
		ok(t, err == wloop.ErrClosed, err)
	})
}

func TestScheduling(t *testing.T) {
	t.Run("YIELD lets other events in between poll batches", func(t *testing.T) {
		inst, _ := load(t, loadOpts{pollBudget: 4})
		done := make(chan any, 1)
		go func() {
			v, err := inst.Call(context.Background(), "yield_many", uint32(2000))
			if err != nil {
				v = err
			}
			done <- v
		}()
		// other calls are still processed while yield_many is running
		served := 0
		for {
			select {
			case v := <-done:
				eq(t, v, uint32(2000))
				ok(t, served > 0, "calls should be served while the guest yields")
				assertQuiescent(t, inst)
				return
			default:
				eq(t, call(t, inst, "add", 1, 1), int32(2))
				served++
			}
		}
	})

	t.Run("background tasks run after the export returns", func(t *testing.T) {
		inst, p := load(t, loadOpts{})
		p.takeLogs()
		call(t, inst, "spawn_logger", uint32(10), "from background")
		eventually(t, "background log", func() bool {
			p.mu.Lock()
			defer p.mu.Unlock()
			return len(p.logs) > 0
		})
		eq(t, p.takeLogs(), []logLine{{2, "from background"}})
		assertQuiescent(t, inst)
	})

	t.Run("does not leak across many async calls", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		round := func() {
			var wg sync.WaitGroup
			errs := make([]error, 50)
			for k := range 50 {
				wg.Add(1)
				go func() { defer wg.Done(); _, errs[k] = inst.Call(context.Background(), "async_add_via_host", 1, 2) }()
			}
			wg.Wait()
			ok(t, errors.Join(errs...) == nil, errors.Join(errs...))
			call(t, inst, "async_fail_via_host", "x")
			callErr(t, inst, "async_fail", uint32(1), "e")
			_, _ = inst.Call(context.Background(), "slow_with_timeout", uint32(1000), uint32(1))
		}
		for range 3 {
			round()
		}
		getAllocStats(t, inst)
		before := getAllocStats(t, inst)
		for range 10 {
			round()
		}
		after := getAllocStats(t, inst)
		eq(t, after.smallSlots, before.smallSlots, "small slots leaked")
		eq(t, after.largeRuns, before.largeRuns, "large runs leaked")
		assertQuiescent(t, inst)
	})
}
