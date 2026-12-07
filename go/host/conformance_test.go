// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop_test

// Runs rust/conformance on the Go host (same as js/host/test/conformance.test.ts).

import (
	"bytes"
	"context"
	"math"
	"strings"
	"testing"
	"time"

	wloop "github.com/jc-lab/wloop/go/host"
)

type allocStats struct {
	spans, cachedSpans, spanPages, largeRuns, largePages, smallSlots, pageRequests, pageReleases uint32
}

func getAllocStats(t testing.TB, inst *wloop.Instance) allocStats {
	t.Helper()
	v, err := wloop.CallAs[[8]uint32](context.Background(), inst, "alloc_stats")
	if err != nil {
		t.Fatal(err)
	}
	return allocStats{v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7]}
}

// The pages held by the Guest allocator must match the pages allocated by the Host page manager.
func assertPagesBalanced(t testing.TB, inst *wloop.Instance) {
	t.Helper()
	getAllocStats(t, inst) // create the span for the result Vec up front
	g := getAllocStats(t, inst)
	h := inst.Stats()
	eq(t, g.spanPages+g.largePages, h.AllocatedPages, "guest/host page accounting mismatch")
	eq(t, (h.BasePages+h.GrownPages)*wloop.PageSize, inst.MemorySize(), "guest must not call memory.grow itself")
}

func TestInstantiation(t *testing.T) {
	t.Run("exposes user exports only", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		names := inst.Module().ExportNames()
		ok(t, len(names) > 10)
		for _, n := range names {
			ok(t, !strings.HasPrefix(n, "wloop_"), n)
		}
		n, found := inst.Module().Arity("sum16")
		ok(t, found && n == 16, "arity sum16", n)
	})

	t.Run("fails clearly when an import is missing", func(t *testing.T) {
		_, err := wloop.New(context.Background(), readWasm(t, "wloop_conformance.wasm"), wloop.Config{
			Imports: wloop.Imports{"app": {"greet": wloop.Func(func(string) string { return "" })}},
		})
		we, _ := err.(*wloop.Error)
		ok(t, we != nil && we.Category == wloop.CategoryNotFound && strings.Contains(we.Message, "app.add"), err)
	})

	t.Run("one module, many instances", func(t *testing.T) {
		p := &probe{}
		m, err := wloop.Compile(context.Background(), readWasm(t, "wloop_conformance.wasm"), wloop.Config{Imports: appImports(p)})
		if err != nil {
			t.Fatal(err)
		}
		defer m.Close(context.Background())
		a, err := m.Instantiate(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		b, err := m.Instantiate(context.Background())
		if err != nil {
			t.Fatal(err)
		}
		eq(t, call(t, a, "add", 2, 3), int32(5))
		eq(t, call(t, b, "greet_via_host", "b"), "hello, b")
		ok(t, a.Close(context.Background()) == nil)
		eq(t, call(t, b, "add", 1, 1), int32(2), "closing one instance leaves others working")
		_, err = a.Call(context.Background(), "add", 1, 1)
		ok(t, err == wloop.ErrClosed, err)
	})
}

func TestScalars(t *testing.T) {
	inst, _ := load(t, loadOpts{})
	ctx := context.Background()

	t.Run("i32 / u32 / bool / char / f32", func(t *testing.T) {
		eq(t, call(t, inst, "add", 40, 2), int32(42))
		eq(t, call(t, inst, "add", int32(math.MaxInt32), 1), int32(math.MinInt32))
		eq(t, call(t, inst, "echo_i32", int32(-7)), int32(-7))
		eq(t, call(t, inst, "echo_u32", uint32(math.MaxUint32)), uint32(math.MaxUint32))
		eq(t, call(t, inst, "echo_bool", true), true)
		eq(t, call(t, inst, "echo_bool", false), false)
		eq(t, call(t, inst, "echo_char", wloop.Char('한')), wloop.Char('한'))
		eq(t, call(t, inst, "echo_char", wloop.Char('😀')), wloop.Char('😀'))
		eq(t, call(t, inst, "echo_f32", float32(1.5)), float32(1.5))
		eq(t, call(t, inst, "nothing"), nil)
	})

	t.Run("i64 / u64 inline and boxed", func(t *testing.T) {
		for _, v := range []int64{0, -1, math.MaxInt32, math.MinInt32, math.MaxInt32 + 1, math.MinInt64, math.MaxInt64} {
			eq(t, call(t, inst, "echo_i64", v), v, "i64", v)
		}
		for _, v := range []uint64{0, math.MaxUint32, math.MaxUint32 + 1, math.MaxUint64} {
			eq(t, call(t, inst, "echo_u64", v), v, "u64", v)
		}
	})

	t.Run("f64 is boxed and exact", func(t *testing.T) {
		for _, v := range []float64{0.1, -1e308, math.SmallestNonzeroFloat64, math.Inf(1)} {
			eq(t, call(t, inst, "echo_f64", v), v)
		}
		ok(t, math.IsNaN(call(t, inst, "echo_f64", math.NaN()).(float64)))
		eq(t, call(t, inst, "echo_f64", 3), 3.0, "integer → f64 conversion (spec 2.7)")
	})

	t.Run("encodes Go values to the expected kinds", func(t *testing.T) {
		type named float32
		cases := []struct {
			v    any
			kind wloop.Kind
		}{
			{nil, wloop.KindUnit}, {(*int)(nil), wloop.KindUnit}, {true, wloop.KindBool},
			{int32(1), wloop.KindI32}, {int8(1), wloop.KindI32}, {uint32(1), wloop.KindU32}, {uint8(1), wloop.KindU32},
			{1, wloop.KindI64}, {int64(1), wloop.KindI64}, {uint64(1), wloop.KindU64}, {uint(1), wloop.KindU64},
			{float32(1), wloop.KindF32}, {named(1), wloop.KindF32}, {0.5, wloop.KindF64}, {wloop.Char('x'), wloop.KindChar},
			{"s", wloop.KindString}, {[]byte{1}, wloop.KindBytes}, {[2]byte{1, 2}, wloop.KindBytes},
			{[]any{1}, wloop.KindList}, {[]string{"a"}, wloop.KindList}, {[2]int{1, 2}, wloop.KindList},
			{map[string]int{"a": 1}, wloop.KindStruct}, {struct{ A int }{1}, wloop.KindStruct},
			{wloop.Struct{Codec: wloop.CodecCBOR}, wloop.KindStruct},
		}
		for _, c := range cases {
			eq(t, call(t, inst, "kind_of", c.v), uint32(c.kind), "kind of", c.v)
		}
	})

	t.Run("applies the numeric coercion rules (spec 2.7)", func(t *testing.T) {
		eq(t, call(t, inst, "echo_u32", int32(5)), uint32(5), "I32 → u32")
		eq(t, call(t, inst, "echo_i64", int32(7)), int64(7), "I32 → i64")
		eq(t, call(t, inst, "echo_i32", 7), int32(7), "I64(inline) → i32")
		wantErr(t, callErr(t, inst, "echo_u32", -1), wloop.CategoryInvalidArgument, "out of range for u32")
		wantErr(t, callErr(t, inst, "echo_i32", uint32(3000000000)), wloop.CategoryInvalidArgument, "out of range")
		wantErr(t, callErr(t, inst, "echo_bool", 1), wloop.CategoryInvalidArgument, "expected BOOL, got I64")
		wantErr(t, callErr(t, inst, "echo_i32", "1"), wloop.CategoryInvalidArgument, `argument 0 \(v\)`)
	})

	t.Run("passes 16 arguments", func(t *testing.T) {
		args := make([]any, 16)
		for k := range args {
			args[k] = int32(k + 1)
		}
		eq(t, call(t, inst, "sum16", args...), int32(136))
	})

	t.Run("typed results with CallAs", func(t *testing.T) {
		n, err := wloop.CallAs[int](ctx, inst, "add", 1, 2)
		ok(t, err == nil && n == 3, n, err)
		_, err = wloop.CallAs[uint8](ctx, inst, "add", 200, 200)
		we, _ := err.(*wloop.Error)
		ok(t, we != nil && we.Category == wloop.CategoryInvalidArgument, err)
	})
}

func TestVariableLength(t *testing.T) {
	inst, _ := load(t, loadOpts{})

	t.Run("strings (short, empty, unicode)", func(t *testing.T) {
		eq(t, call(t, inst, "echo_string", "hello"), "hello")
		eq(t, call(t, inst, "echo_string", ""), "")
		eq(t, call(t, inst, "echo_string", "안녕 🌏"), "안녕 🌏")
		eq(t, call(t, inst, "string_len", "안녕"), uint32(6))
		eq(t, call(t, inst, "concat", "foo", "bar"), "foobar")
	})

	t.Run("long form (> 65535 bytes) in both directions", func(t *testing.T) {
		big := strings.Repeat("x", 70000) + "끝"
		eq(t, call(t, inst, "echo_string", big), big)
		eq(t, len(call(t, inst, "repeat", "ab", uint32(100000)).(string)), 200000)
		data := make([]byte, 300000)
		sum := uint64(0)
		for k := range data {
			data[k] = byte(k % 251)
			sum += uint64(data[k])
		}
		ok(t, bytes.Equal(call(t, inst, "echo_bytes", data).([]byte), data))
		eq(t, call(t, inst, "bytes_sum", data), sum)
		eq(t, call(t, inst, "string_len", strings.Repeat("가", 30000)), uint32(90000))
	})

	t.Run("empty bytes", func(t *testing.T) {
		eq(t, call(t, inst, "echo_bytes", []byte{}), []byte{})
	})

	t.Run("lists", func(t *testing.T) {
		eq(t, call(t, inst, "echo_list", []string{"a", "", "다"}), []any{"a", "", "다"})
		eq(t, call(t, inst, "echo_list", []string{}), []any{})
		eq(t, call(t, inst, "sum_list", []any{int32(1), int64(2), uint32(3), -10}), int64(-4))
		r, err := wloop.CallAs[[]uint32](context.Background(), inst, "range_list", uint32(70000))
		ok(t, err == nil && len(r) == 70000 && r[69999] == 69999, err)
		wantErr(t, callErr(t, inst, "sum_list", []any{1, "two"}), wloop.CategoryInvalidArgument, "list element 1")
	})

	t.Run("structs (JSON codec ↔ Go values)", func(t *testing.T) {
		type payload struct {
			Name string `json:"name"`
			N    []int  `json:"n"`
		}
		in := payload{"wloop", []int{1, 2, 3}}
		out, err := wloop.CallAs[payload](context.Background(), inst, "echo_struct", in)
		ok(t, err == nil, err)
		eq(t, out, in)
		raw := wloop.Struct{Codec: wloop.CodecMsgpack, Data: []byte{0x93, 1, 2, 3}}
		eq(t, call(t, inst, "echo_struct", raw), raw)
	})

	t.Run("option", func(t *testing.T) {
		eq(t, call(t, inst, "maybe", 3), "n=3")
		eq(t, call(t, inst, "maybe", -1), nil)
		s, err := wloop.CallAs[*string](context.Background(), inst, "maybe", -1)
		ok(t, err == nil && s == nil)
	})
}

func TestErrors(t *testing.T) {
	t.Run("guest errors become *wloop.Error", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		e := callErr(t, inst, "fail", uint32(7), "boom")
		wantErr(t, e, wloop.CategoryGuest, "^boom$")
		eq(t, e.Code, uint32(7))
		e = callErr(t, inst, "fail_code", uint32(9))
		wantErr(t, e, wloop.CategoryGuest, "")
		eq(t, e.Code, uint32(9))
		eq(t, call(t, inst, "checked_div", 7, 2), int32(3))
		wantErr(t, callErr(t, inst, "checked_div", 1, 0), wloop.CategoryGuest, "division by zero")
	})

	t.Run("host-side argument errors do not reach the guest", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		wantErr(t, callErr(t, inst, "add", 1), wloop.CategoryInvalidArgument, "takes 2 argument")
		wantErr(t, callErr(t, inst, "no_such_fn"), wloop.CategoryNotFound, "")
		wantErr(t, callErr(t, inst, "echo_bytes", make(chan int)), wloop.CategoryInvalidArgument, "cannot encode")
		eq(t, call(t, inst, "add", 1, 1), int32(2), "instance still usable")
	})

	t.Run("a panic poisons the instance", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		wantErr(t, callErr(t, inst, "panic_now", "kaboom"), wloop.CategoryTrap, `guest panicked: (?s).*kaboom`)
		ok(t, inst.Poisoned() != nil)
		wantErr(t, callErr(t, inst, "add", 1, 2), wloop.CategoryTrap, "poisoned")
	})
}

func TestHostImports(t *testing.T) {
	t.Run("borrowed args in, owned results out", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		eq(t, call(t, inst, "greet_via_host", "wloop"), "hello, wloop")
		eq(t, call(t, inst, "add_via_host", 20, 22), int32(42))
		long := strings.Repeat("b", 70000)
		eq(t, call(t, inst, "echo_list_via_host", []string{"a", long}), []any{"a", long})
	})

	t.Run("large borrowed buffers round-trip through the host", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		for _, n := range []uint32{0, 1, 65535, 65536, 500000} {
			eq(t, call(t, inst, "echo_bytes_via_host", n), true, "n", n)
		}
	})

	t.Run("host errors become Err on the guest side", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		eq(t, call(t, inst, "fail_via_host", "nope"), "caught HOST: nope")
	})

	t.Run("ERROR detail round-trips in both directions", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		for _, withMessage := range []bool{true, false} {
			e := callErr(t, inst, "fail_with_detail", `{"a":[1,"b"]}`, withMessage)
			eq(t, e.Category, wloop.CategoryGuest)
			eq(t, e.Code, uint32(7))
			want := ""
			if withMessage {
				want = "with detail"
			}
			eq(t, e.Message, want)
			eq(t, e.Detail, any(wloop.Struct{Codec: wloop.CodecJSON, Data: []byte(`{"a":[1,"b"]}`)}))
		}
		eq(t, call(t, inst, "detail_via_host", `{"b":[1,2]}`), `9:{"b":[1,2]}`)
	})

	t.Run("wloop_std provides random bytes and wall-clock time", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		for _, fn := range []string{"std_random_bytes", "std_getrandom"} {
			a := call(t, inst, fn, uint32(70_000)).([]byte) // more than one 64 KiB chunk
			b := call(t, inst, fn, uint32(70_000)).([]byte)
			eq(t, len(a), 70_000)
			ok(t, !bytes.Equal(a, b), fn+": two calls returned the same bytes")
		}
		ms := call(t, inst, "std_unix_time_ms").(int64)
		ok(t, time.Since(time.UnixMilli(ms)).Abs() < 5*time.Second, ms)
		secs := call(t, inst, "std_system_time_secs").(uint64)
		ok(t, time.Since(time.Unix(int64(secs), 0)).Abs() < 5*time.Second, secs)
	})

	t.Run("host panics become HOST errors", func(t *testing.T) {
		inst, _ := load(t, loadOpts{overrides: map[string]wloop.HostFunc{
			"fail": wloop.Func(func(string) string { panic("oops") }),
		}})
		eq(t, call(t, inst, "fail_via_host", "x"), "caught HOST: panic in app.fail: oops")
	})

	t.Run("unchecked host errors trap the guest", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		wantErr(t, callErr(t, inst, "fail_via_host_unchecked", "bad"), wloop.CategoryTrap, `app\.fail failed: HOST\(0\): bad`)
	})

	t.Run("logs reach the host logger", func(t *testing.T) {
		inst, p := load(t, loadOpts{})
		p.takeLogs()
		call(t, inst, "log_message", uint32(2), "hi from guest")
		call(t, inst, "log_message", uint32(4), "오류")
		eq(t, p.takeLogs(), []logLine{{2, "hi from guest"}, {4, "오류"}})
	})

	t.Run("re-entrant calls from a host function are rejected", func(t *testing.T) {
		var inner error
		var inst *wloop.Instance
		inst, _ = load(t, loadOpts{overrides: map[string]wloop.HostFunc{
			"greet": func(c *wloop.HostCall, _ []any) (any, error) {
				_, inner = c.Instance.Call(context.Background(), "add", 1, 2)
				_ = c.Instance.Stats() // queries run directly on the loop
				return "ok", nil
			},
		}})
		eq(t, call(t, inst, "greet_via_host", "a"), "ok")
		ok(t, inner != nil && strings.Contains(inner.Error(), "re-entrant"), inner)
	})
}

func TestMemory(t *testing.T) {
	t.Run("guest and host page accounting agree", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		call(t, inst, "echo_string", strings.Repeat("x", 200000))
		assertPagesBalanced(t, inst)
	})

	t.Run("does not leak across many calls", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		big := strings.Repeat("y", 100000)
		list := make([]string, 100)
		for k := range list {
			list[k] = "item-" + string(rune('a'+k%26))
		}
		round := func(k int) {
			call(t, inst, "echo_string", big)
			call(t, inst, "echo_list", list)
			call(t, inst, "echo_list_via_host", list)
			call(t, inst, "echo_i64", int64(1)<<62)
			call(t, inst, "echo_f64", 1.25)
			call(t, inst, "echo_struct", map[string]int{"i": k})
			callErr(t, inst, "fail", uint32(1), "e")
			eq(t, call(t, inst, "fail_via_host", "z"), "caught HOST: z")
		}
		for k := range 3 {
			round(k)
		}
		before := getAllocStats(t, inst)
		for k := range 300 {
			round(k)
		}
		after := getAllocStats(t, inst)
		eq(t, after.smallSlots, before.smallSlots, "small slots leaked")
		eq(t, after.largeRuns, before.largeRuns, "large runs leaked")
		assertPagesBalanced(t, inst)
	})

	t.Run("allocator stress inside the guest", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		eq(t, call(t, inst, "alloc_stress", uint32(20000), uint32(1), uint32(300000)), uint32(0))
		eq(t, call(t, inst, "alloc_stress", uint32(20000), uint32(7), uint32(2000)), uint32(0))
		eq(t, getAllocStats(t, inst).largeRuns, uint32(0))
		assertPagesBalanced(t, inst)
		committed := inst.Stats().CommittedPages
		eq(t, call(t, inst, "alloc_stress", uint32(20000), uint32(1), uint32(300000)), uint32(0))
		ok(t, float64(inst.Stats().CommittedPages) <= float64(committed)*1.05, "fragmentation", inst.Stats().CommittedPages, committed)
	})

	t.Run("memory grows beyond a single page run on demand", func(t *testing.T) {
		inst, _ := load(t, loadOpts{})
		eq(t, call(t, inst, "hold_mib", uint32(64)), true)
		ok(t, inst.Stats().AllocatedPages >= 1024, inst.Stats())
		assertPagesBalanced(t, inst)
	})

	t.Run("maxPages is enforced and surfaces as allocation failure", func(t *testing.T) {
		inst, _ := load(t, loadOpts{maxPages: 64})
		eq(t, call(t, inst, "hold_mib", uint32(8)), false)
		ok(t, inst.Stats().Failures >= 1)
		eq(t, call(t, inst, "add", 1, 2), int32(3))
		ok(t, inst.Stats().CommittedPages <= 64)
	})

	t.Run("host-side encoding fails with OOM when the guest is full", func(t *testing.T) {
		inst, _ := load(t, loadOpts{maxPages: 32})
		wantErr(t, callErr(t, inst, "echo_bytes", make([]byte, 4<<20)), wloop.CategoryOOM, "")
		eq(t, call(t, inst, "add", 1, 1), int32(2))
	})
}
