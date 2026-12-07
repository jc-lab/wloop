// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

import (
	"encoding/binary"
	"encoding/json"
	"math"
	"reflect"
	"unicode/utf8"
)

// Go value ⇄ TV conversion (spec/ABI.md chapters 2 and 5).
//
// Decoded result types:
//
//	UNIT → nil, BOOL → bool, I32 → int32, U32 → uint32, F32 → float32, CHAR → Char,
//	I64 → int64, U64 → uint64, F64 → float64, BYTES → []byte, STRING → string,
//	STRUCT → Struct, LIST → []any, ERROR → *Error
//
// Encoding accepts the types above plus int/int8/int16 (→ I32 or I64), uint/uint8/uint16, pointers (nil → UNIT),
// any slice/array (→ LIST), map/struct (→ JSON STRUCT) and error (→ ERROR).

// Char is the CHAR kind (a Unicode scalar value). It is a separate type to distinguish it from rune (rune = int32 = I32).
type Char rune

// Struct is encoded data with an attached codec.
type Struct struct {
	Codec Codec
	Data  []byte
}

// JSONStruct turns v into a JSON STRUCT.
func JSONStruct(v any) (Struct, error) {
	b, err := json.Marshal(v)
	if err != nil {
		return Struct{}, invalidArg("JSON STRUCT: %v", err)
	}
	return Struct{Codec: CodecJSON, Data: b}, nil
}

// Unmarshal decodes a JSON STRUCT into v.
func (s Struct) Unmarshal(v any) error {
	if s.Codec != CodecJSON {
		return invalidArg("STRUCT codec %d is not JSON", s.Codec)
	}
	if err := json.Unmarshal(s.Data, v); err != nil {
		return invalidArg("invalid JSON STRUCT: %v", err)
	}
	return nil
}

// guestMem is the codec's gateway to Guest memory.
type guestMem interface {
	// bytes is a view of the whole current memory. It must be re-fetched after an allocation (grow).
	bytes() []byte
	// alloc is wloop_alloc. Fails with an OOM *Error.
	alloc(size, align uint32) (uint32, error)
	free(ptr, size, align uint32) error
	freeTv(t tv) error
}

var le = binary.LittleEndian

// ---------------------------------------------------------------------------
// Encoding (Host → Guest, OWNED). On failure, frees any memory allocated so far.
// ---------------------------------------------------------------------------

func encode(m guestMem, v any) (tv, error) {
	switch x := v.(type) {
	case nil:
		return 0, nil
	case tv:
		return x, nil
	case bool:
		return makeTv(KindBool, 0, 0, b2u(x)), nil
	case int32:
		return makeTv(KindI32, 0, 0, uint32(x)), nil
	case int16:
		return makeTv(KindI32, 0, 0, uint32(int32(x))), nil
	case int8:
		return makeTv(KindI32, 0, 0, uint32(int32(x))), nil
	case uint32:
		return makeTv(KindU32, 0, 0, x), nil
	case uint16:
		return makeTv(KindU32, 0, 0, uint32(x)), nil
	case uint8:
		return makeTv(KindU32, 0, 0, uint32(x)), nil
	case float32:
		return makeTv(KindF32, 0, 0, math.Float32bits(x)), nil
	case Char:
		if !utf8.ValidRune(rune(x)) {
			return 0, invalidArg("CHAR: invalid code point %d", x)
		}
		return makeTv(KindChar, 0, 0, uint32(x)), nil
	case int:
		return encodeI64(m, int64(x))
	case int64:
		return encodeI64(m, x)
	case uint:
		return encodeU64(m, uint64(x))
	case uint64:
		return encodeU64(m, x)
	case float64:
		return encodeBox(m, KindF64, math.Float64bits(x))
	case string:
		return encodeBytes(m, KindString, 0, []byte(x))
	case []byte:
		return encodeBytes(m, KindBytes, 0, x)
	case Struct:
		return encodeBytes(m, KindStruct, uint8(x.Codec&7)<<flagCodecShift, x.Data)
	case *Error:
		if x == nil {
			return 0, nil
		}
		return encodeError(m, x)
	case error:
		return encodeError(m, asWireError(x))
	case []any:
		return encodeList(m, len(x), func(i int) any { return x[i] })
	}
	return encodeReflect(m, reflect.ValueOf(v))
}

func encodeReflect(m guestMem, rv reflect.Value) (tv, error) {
	switch rv.Kind() {
	case reflect.Pointer, reflect.Interface:
		if rv.IsNil() {
			return 0, nil
		}
		return encode(m, rv.Elem().Interface())
	case reflect.Slice, reflect.Array:
		if rv.Type().Elem().Kind() == reflect.Uint8 {
			b := make([]byte, rv.Len())
			reflect.Copy(reflect.ValueOf(b), rv)
			return encodeBytes(m, KindBytes, 0, b)
		}
		return encodeList(m, rv.Len(), func(i int) any { return rv.Index(i).Interface() })
	case reflect.Map, reflect.Struct:
		s, err := JSONStruct(rv.Interface())
		if err != nil {
			return 0, err
		}
		return encode(m, s)
	// named basic types (type Celsius float64, etc.)
	case reflect.Bool:
		return encode(m, rv.Bool())
	case reflect.Int, reflect.Int64:
		return encode(m, rv.Int())
	case reflect.Int8, reflect.Int16, reflect.Int32:
		return encode(m, int32(rv.Int()))
	case reflect.Uint, reflect.Uint64, reflect.Uintptr:
		return encode(m, rv.Uint())
	case reflect.Uint8, reflect.Uint16, reflect.Uint32:
		return encode(m, uint32(rv.Uint()))
	case reflect.Float32:
		return encode(m, float32(rv.Float()))
	case reflect.Float64:
		return encode(m, rv.Float())
	case reflect.String:
		return encode(m, rv.String())
	}
	return 0, invalidArg("cannot encode value of type %s", rv.Type())
}

func b2u(b bool) uint32 {
	if b {
		return 1
	}
	return 0
}

func encodeI64(m guestMem, v int64) (tv, error) {
	if v >= math.MinInt32 && v <= math.MaxInt32 {
		return makeTv(KindI64, flagInlineSmall, 0, uint32(int32(v))), nil
	}
	return encodeBox(m, KindI64, uint64(v))
}

func encodeU64(m guestMem, v uint64) (tv, error) {
	if v <= math.MaxUint32 {
		return makeTv(KindU64, flagInlineSmall, 0, uint32(v)), nil
	}
	return encodeBox(m, KindU64, v)
}

func encodeBox(m guestMem, kind Kind, bits uint64) (tv, error) {
	p, err := m.alloc(8, 8)
	if err != nil {
		return 0, err
	}
	le.PutUint64(m.bytes()[p:], bits)
	return makeTv(kind, flagOwned, 0, p), nil
}

// ptrLenTv builds (ptr, len) in the short or long form. The long form allocates a new descriptor.
func ptrLenTv(m guestMem, kind Kind, flags uint8, ptr, n uint32) (tv, error) {
	if n == 0 {
		return makeTv(kind, flags, 0, 0), nil
	}
	if n <= shortMaxLen {
		return makeTv(kind, flags, uint16(n), ptr), nil
	}
	d, err := m.alloc(8, 4)
	if err != nil {
		return 0, err
	}
	b := m.bytes()
	le.PutUint32(b[d:], ptr)
	le.PutUint32(b[d+4:], n)
	return makeTv(kind, flags|flagIndirect, 0, d), nil
}

func encodeBytes(m guestMem, kind Kind, extra uint8, data []byte) (tv, error) {
	flags := flagOwned | extra
	if len(data) == 0 {
		return makeTv(kind, flags, 0, 0), nil
	}
	if uint64(len(data)) > math.MaxUint32 {
		return 0, invalidArg("%s of %d bytes is too large", kind, len(data))
	}
	n := uint32(len(data))
	p, err := m.alloc(n, 1)
	if err != nil {
		return 0, err
	}
	copy(m.bytes()[p:], data)
	t, err := ptrLenTv(m, kind, flags, p, n)
	if err != nil {
		_ = m.free(p, n, 1) // descriptor allocation failed: free only the data
		return 0, err
	}
	return t, nil
}

func encodeList(m guestMem, n int, item func(int) any) (out tv, err error) {
	if n == 0 {
		return makeTv(KindList, flagOwned, 0, 0), nil
	}
	if n > math.MaxUint32/8 {
		return 0, invalidArg("LIST of %d items is too large", n)
	}
	done := make([]tv, 0, n)
	defer func() {
		if err != nil {
			for _, t := range done {
				_ = m.freeTv(t)
			}
		}
	}()
	for i := range n {
		t, err := encode(m, item(i))
		if err != nil {
			return 0, err
		}
		done = append(done, t)
	}
	size := uint32(n) * 8
	p, err := m.alloc(size, 8)
	if err != nil {
		return 0, err
	}
	b := m.bytes()
	for i, t := range done {
		le.PutUint64(b[p+uint32(i)*8:], uint64(t))
	}
	out, err = ptrLenTv(m, KindList, flagOwned, p, uint32(n))
	if err != nil {
		_ = m.free(p, size, 8)
	}
	return out, err
}

// encodeError builds an ERROR TV. Uses no memory if there is no message.
func encodeError(m guestMem, e *Error) (tv, error) {
	if e.Message == "" && e.Detail == nil {
		return errorInline(e.Category, e.Code), nil
	}
	var msg, detail tv // UNIT
	var err error
	if e.Message != "" {
		if msg, err = encodeBytes(m, KindString, 0, []byte(e.Message)); err != nil {
			return 0, err
		}
	}
	if e.Detail != nil {
		if detail, err = encode(m, e.Detail); err != nil {
			_ = m.freeTv(msg)
			return 0, err
		}
	}
	rec, err := m.alloc(24, 8)
	if err != nil {
		_ = m.freeTv(msg)
		_ = m.freeTv(detail)
		return 0, err
	}
	b := m.bytes()
	le.PutUint32(b[rec:], e.Code)
	le.PutUint32(b[rec+4:], uint32(e.Category))
	le.PutUint64(b[rec+8:], uint64(msg))
	le.PutUint64(b[rec+16:], uint64(detail))
	return makeTv(KindError, flagOwned, uint16(e.Category), rec), nil
}

func errorInline(c Category, code uint32) tv {
	return makeTv(KindError, flagInlineSmall, uint16(c), code)
}

// encodeHostError turns a Host error into an ERROR TV to return to the Guest. Falls back to the memory-free form if encoding fails.
func encodeHostError(m guestMem, err error) tv {
	e := asWireError(err)
	t, encErr := encodeError(m, e)
	if encErr != nil {
		return errorInline(e.Category, e.Code)
	}
	return t
}

// ---------------------------------------------------------------------------
// Decoding (Guest → Host). Always copies and never frees Guest memory.
// An ERROR TV is returned as an *Error value, not as an error.
// ---------------------------------------------------------------------------

func decode(m guestMem, t tv) (any, error) {
	p := t.payload()
	switch t.kind() {
	case KindUnit:
		return nil, nil
	case KindBool:
		if p > 1 {
			return nil, invalidArg("invalid BOOL payload %d", p)
		}
		return p == 1, nil
	case KindI32:
		return int32(p), nil
	case KindU32:
		return p, nil
	case KindF32:
		return math.Float32frombits(p), nil
	case KindChar:
		if !utf8.ValidRune(rune(p)) || p > utf8.MaxRune {
			return nil, invalidArg("invalid CHAR %d", p)
		}
		return Char(p), nil
	case KindI64:
		if t.inline() {
			return int64(int32(p)), nil
		}
		v, err := readU64(m, p)
		return int64(v), err
	case KindU64:
		if t.inline() {
			return uint64(p), nil
		}
		return readU64(m, p)
	case KindF64:
		v, err := readU64(m, p)
		return math.Float64frombits(v), err
	case KindBytes:
		b, err := readSlice(m, t)
		if err != nil {
			return nil, err
		}
		return append([]byte{}, b...), nil
	case KindString:
		b, err := readSlice(m, t)
		if err != nil {
			return nil, err
		}
		if !utf8.Valid(b) {
			return nil, invalidArg("STRING is not valid UTF-8")
		}
		return string(b), nil
	case KindStruct:
		b, err := readSlice(m, t)
		if err != nil {
			return nil, err
		}
		return Struct{Codec: t.codec(), Data: append([]byte{}, b...)}, nil
	case KindList:
		ptr, n, err := ptrLen(m, t)
		if err != nil {
			return nil, err
		}
		if err := checkRange(m, ptr, uint64(n)*8); err != nil {
			return nil, err
		}
		out := make([]any, n)
		for i := range out {
			item := tv(le.Uint64(m.bytes()[ptr+uint32(i)*8:]))
			if out[i], err = decode(m, item); err != nil {
				return nil, err
			}
		}
		return out, nil
	case KindError:
		return decodeError(m, t)
	}
	return nil, invalidArg("unsupported TV kind %s", t.kind())
}

func decodeError(m guestMem, t tv) (*Error, error) {
	c := Category(t.aux())
	if t.inline() {
		return &Error{Category: c, Code: t.payload()}, nil
	}
	rec := t.payload()
	if err := checkRange(m, rec, 24); err != nil {
		return nil, err
	}
	b := m.bytes()
	e := &Error{Category: c, Code: le.Uint32(b[rec:])}
	if msg := tv(le.Uint64(b[rec+8:])); msg.kind() == KindString {
		s, err := decode(m, msg)
		if err != nil {
			return nil, err
		}
		e.Message = s.(string)
	}
	if d := tv(le.Uint64(b[rec+16:])); d.kind() != KindUnit {
		v, err := decode(m, d)
		if err != nil {
			return nil, err
		}
		e.Detail = v
	}
	return e, nil
}

func checkRange(m guestMem, p uint32, n uint64) error {
	if uint64(p)+n > uint64(len(m.bytes())) {
		return invalidArg("range [%d, %d) is out of bounds", p, uint64(p)+n)
	}
	return nil
}

func readU64(m guestMem, p uint32) (uint64, error) {
	if err := checkRange(m, p, 8); err != nil {
		return 0, err
	}
	return le.Uint64(m.bytes()[p:]), nil
}

func ptrLen(m guestMem, t tv) (uint32, uint32, error) {
	if !t.indirect() {
		return t.payload(), uint32(t.aux()), nil
	}
	d := t.payload()
	if err := checkRange(m, d, 8); err != nil {
		return 0, 0, err
	}
	b := m.bytes()
	return le.Uint32(b[d:]), le.Uint32(b[d+4:]), nil
}

// readSlice returns a view into Guest memory (not a copy).
func readSlice(m guestMem, t tv) ([]byte, error) {
	p, n, err := ptrLen(m, t)
	if err != nil || n == 0 {
		return nil, err
	}
	if err := checkRange(m, p, uint64(n)); err != nil {
		return nil, err
	}
	return m.bytes()[p : p+n], nil
}
