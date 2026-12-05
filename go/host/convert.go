// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

import (
	"context"
	"fmt"
	"math"
	"reflect"
)

// Rules for converting decoded values (any) into Go types (including spec/ABI.md 2.7 numeric conversion).
//
//   - Integer types: accepted if the I32/U32/I64/U64 value is in range.
//   - float32/float64: floating-point values, or integers that are exactly representable.
//   - Pointers: UNIT → nil (Option).
//   - slice/array: LIST converted element by element; []byte/[N]byte from BYTES.
//   - struct/map: JSON STRUCT.
//   - If an ERROR arrives where another type is expected, that error is returned as is.

// As converts a decoded value to T.
func As[T any](v any) (T, error) {
	var zero T
	rv, err := assign(v, reflect.TypeFor[T]())
	if err != nil {
		return zero, err
	}
	return rv.Interface().(T), nil
}

// CallAs converts the result of Instance.Call to T.
func CallAs[T any](ctx context.Context, inst *Instance, name string, args ...any) (T, error) {
	v, err := inst.Call(ctx, name, args...)
	if err != nil {
		var zero T
		return zero, err
	}
	return As[T](v)
}

var (
	typeStruct = reflect.TypeFor[Struct]()
	typeChar   = reflect.TypeFor[Char]()
	typeError  = reflect.TypeFor[error]()
	typeErrPtr = reflect.TypeFor[*Error]()
	typeCtx    = reflect.TypeFor[context.Context]()
	typeCall   = reflect.TypeFor[*HostCall]()
)

func typeName(v any) string {
	if v == nil {
		return "UNIT"
	}
	return fmt.Sprintf("%T", v)
}

func assign(v any, t reflect.Type) (reflect.Value, error) {
	if e, ok := v.(*Error); ok && t != typeErrPtr && t != typeError && t.Kind() != reflect.Interface {
		return reflect.Value{}, e
	}
	mismatch := func() (reflect.Value, error) {
		return reflect.Value{}, invalidArg("expected %s, got %s", t, typeName(v))
	}
	switch t {
	case typeStruct:
		if s, ok := v.(Struct); ok {
			return reflect.ValueOf(s), nil
		}
		return mismatch()
	case typeChar:
		if c, ok := v.(Char); ok {
			return reflect.ValueOf(c), nil
		}
		return mismatch()
	case typeError, typeErrPtr:
		out := reflect.New(t).Elem()
		if v == nil {
			return out, nil
		}
		if e, ok := v.(*Error); ok {
			out.Set(reflect.ValueOf(e))
			return out, nil
		}
		return mismatch()
	}
	out := reflect.New(t).Elem()
	switch t.Kind() {
	case reflect.Interface:
		if v != nil {
			rv := reflect.ValueOf(v)
			if !rv.Type().AssignableTo(t) {
				return mismatch()
			}
			out.Set(rv)
		}
		return out, nil
	case reflect.Pointer:
		if v == nil {
			return out, nil
		}
		e, err := assign(v, t.Elem())
		if err != nil {
			return out, err
		}
		p := reflect.New(t.Elem())
		p.Elem().Set(e)
		return p, nil
	case reflect.Bool:
		b, ok := v.(bool)
		if !ok {
			return mismatch()
		}
		out.SetBool(b)
	case reflect.Int, reflect.Int8, reflect.Int16, reflect.Int32, reflect.Int64:
		i, u, signed, ok := integer(v)
		if !ok {
			return mismatch()
		}
		if (!signed && u > math.MaxInt64) || out.OverflowInt(i) {
			return reflect.Value{}, invalidArg("value %s out of range for %s", fmtInt(i, u, signed), t)
		}
		out.SetInt(i)
	case reflect.Uint, reflect.Uint8, reflect.Uint16, reflect.Uint32, reflect.Uint64, reflect.Uintptr:
		i, u, signed, ok := integer(v)
		if !ok {
			return mismatch()
		}
		if (signed && i < 0) || out.OverflowUint(u) {
			return reflect.Value{}, invalidArg("value %s out of range for %s", fmtInt(i, u, signed), t)
		}
		out.SetUint(u)
	case reflect.Float32, reflect.Float64:
		f, ok := float(v, t.Kind() == reflect.Float32)
		if !ok {
			return mismatch()
		}
		out.SetFloat(f)
	case reflect.String:
		s, ok := v.(string)
		if !ok {
			return mismatch()
		}
		out.SetString(s)
	case reflect.Slice:
		if t.Elem().Kind() == reflect.Uint8 {
			b, ok := v.([]byte)
			if !ok {
				return mismatch()
			}
			return reflect.ValueOf(b).Convert(t), nil
		}
		items, ok := v.([]any)
		if !ok {
			return mismatch()
		}
		out = reflect.MakeSlice(t, len(items), len(items))
		for i, it := range items {
			e, err := assign(it, t.Elem())
			if err != nil {
				return out, elemError(i, err)
			}
			out.Index(i).Set(e)
		}
	case reflect.Array:
		if t.Elem().Kind() == reflect.Uint8 {
			b, ok := v.([]byte)
			if !ok || len(b) != t.Len() {
				return mismatch()
			}
			reflect.Copy(out, reflect.ValueOf(b))
			return out, nil
		}
		items, ok := v.([]any)
		if !ok || len(items) != t.Len() {
			return mismatch()
		}
		for i, it := range items {
			e, err := assign(it, t.Elem())
			if err != nil {
				return out, elemError(i, err)
			}
			out.Index(i).Set(e)
		}
	case reflect.Struct, reflect.Map:
		s, ok := v.(Struct)
		if !ok {
			return mismatch()
		}
		p := reflect.New(t)
		if err := s.Unmarshal(p.Interface()); err != nil {
			return out, err
		}
		return p.Elem(), nil
	default:
		return reflect.Value{}, invalidArg("unsupported target type %s", t)
	}
	return out, nil
}

func elemError(i int, err error) error {
	if e, ok := err.(*Error); ok && e.Category == CategoryInvalidArgument {
		return &Error{Category: e.Category, Code: e.Code, Message: fmt.Sprintf("list element %d: %s", i, e.Error())}
	}
	return err
}

func fmtInt(i int64, u uint64, signed bool) string {
	if signed {
		return fmt.Sprint(i)
	}
	return fmt.Sprint(u)
}

// integer extracts an integer-kind value as (signed value, unsigned value, is signed).
func integer(v any) (int64, uint64, bool, bool) {
	switch x := v.(type) {
	case int32:
		return int64(x), uint64(x), true, true
	case int64:
		return x, uint64(x), true, true
	case uint32:
		return int64(x), uint64(x), false, true
	case uint64:
		return int64(x), x, false, true
	}
	return 0, 0, false, false
}

func float(v any, to32 bool) (float64, bool) {
	switch x := v.(type) {
	case float32:
		return float64(x), true
	case float64:
		if to32 {
			return float64(float32(x)), true
		}
		return x, true
	}
	i, u, signed, ok := integer(v)
	if !ok {
		return 0, false
	}
	f := float64(u)
	if signed {
		f = float64(i)
	}
	if to32 {
		// only if exactly representable
		if signed && int64(float32(f)) != i || !signed && uint64(float32(f)) != u {
			return 0, false
		}
		return f, true
	}
	if math.Abs(f) > 1<<53 {
		return 0, false
	}
	return f, true
}

// ---------------------------------------------------------------------------
// Typed Go function → HostFunc
// ---------------------------------------------------------------------------

// Func wraps a plain Go function as a synchronous HostFunc.
//
// Function shape: func([ctx context.Context | call *HostCall,] args...) ([result,] [error])
// Arguments are converted using the rules above. It runs on the loop goroutine, so it must not block for long: use AsyncFunc for that.
func Func(fn any) HostFunc {
	return adapt(fn, false)
}

// AsyncFunc wraps a Go function as an asynchronous HostFunc. The function runs on a new goroutine,
// and ctx is cancelled when the Guest stops waiting (cancellation or timeout).
func AsyncFunc(fn any) HostFunc {
	return adapt(fn, true)
}

func adapt(fn any, async bool) HostFunc {
	rv := reflect.ValueOf(fn)
	t := rv.Type()
	if t.Kind() != reflect.Func || t.IsVariadic() {
		panic(fmt.Sprintf("wloop.Func: expected a non-variadic function, got %s", t))
	}
	first := 0
	ctxKind := reflect.Type(nil)
	if t.NumIn() > 0 && (t.In(0) == typeCtx || t.In(0) == typeCall) {
		first, ctxKind = 1, t.In(0)
	}
	nOut := t.NumOut()
	hasErr := nOut > 0 && t.Out(nOut-1) == typeError
	hasVal := nOut == 2 || (nOut == 1 && !hasErr)
	if nOut > 2 || (nOut == 2 && !hasErr) {
		panic(fmt.Sprintf("wloop.Func: results must be (), (R), (error) or (R, error), got %s", t))
	}
	nArgs := t.NumIn() - first

	invoke := func(ctx context.Context, call *HostCall, in []reflect.Value) (any, error) {
		switch ctxKind {
		case typeCtx:
			in[0] = reflect.ValueOf(ctx)
		case typeCall:
			in[0] = reflect.ValueOf(call)
		}
		out := rv.Call(in)
		var err error
		if hasErr {
			if e := out[nOut-1]; !e.IsNil() {
				err = e.Interface().(error)
			}
		}
		if err != nil {
			return nil, err
		}
		if hasVal {
			return out[0].Interface(), nil
		}
		return nil, nil
	}

	return func(call *HostCall, args []any) (any, error) {
		if len(args) != nArgs {
			return nil, invalidArg("%s.%s takes %d argument(s), got %d", call.Module, call.Name, nArgs, len(args))
		}
		in := make([]reflect.Value, t.NumIn())
		for i, a := range args {
			v, err := assign(a, t.In(first+i))
			if err != nil {
				if e, ok := err.(*Error); ok && e.Category == CategoryInvalidArgument {
					return nil, invalidArg("%s.%s argument %d: %s", call.Module, call.Name, i, e.Error())
				}
				return nil, err
			}
			in[first+i] = v
		}
		if !async {
			return invoke(call.Context(), call, in)
		}
		return Async(func(ctx context.Context) (any, error) { return invoke(ctx, call, in) }), nil
	}
}
