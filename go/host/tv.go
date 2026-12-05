// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

import "fmt"

// Tagged Value constants and bit operations (spec/ABI.md chapter 2, Appendix A).

// ABIVersion is the wloop ABI version supported by this host.
const ABIVersion = 1

// PageSize is the wasm page size (64 KiB).
const PageSize = 65536

const shortMaxLen = 0xffff

// Kind is the top 8 bits of a TV.
type Kind uint8

const (
	KindUnit     Kind = 0x00
	KindBool     Kind = 0x01
	KindI32      Kind = 0x02
	KindU32      Kind = 0x03
	KindF32      Kind = 0x04
	KindChar     Kind = 0x05
	KindI64      Kind = 0x08
	KindU64      Kind = 0x09
	KindF64      Kind = 0x0a
	KindBytes    Kind = 0x10
	KindString   Kind = 0x11
	KindStruct   Kind = 0x12
	KindList     Kind = 0x13
	KindHandle   Kind = 0x20
	KindPromiseG Kind = 0x30
	KindPromiseH Kind = 0x31
	KindError    Kind = 0x3f
)

var kindNames = map[Kind]string{
	KindUnit: "UNIT", KindBool: "BOOL", KindI32: "I32", KindU32: "U32", KindF32: "F32", KindChar: "CHAR",
	KindI64: "I64", KindU64: "U64", KindF64: "F64", KindBytes: "BYTES", KindString: "STRING",
	KindStruct: "STRUCT", KindList: "LIST", KindHandle: "HANDLE", KindPromiseG: "PROMISE_G",
	KindPromiseH: "PROMISE_H", KindError: "ERROR",
}

func (k Kind) String() string {
	if n, ok := kindNames[k]; ok {
		return n
	}
	return fmt.Sprintf("UNKNOWN(0x%x)", uint8(k))
}

const (
	flagOwned       = 0x01
	flagIndirect    = 0x02
	flagCodecMask   = 0x1c
	flagCodecShift  = 2
	flagInlineSmall = 0x20
)

// Codec is the encoding of STRUCT data.
type Codec uint8

const (
	CodecRaw     Codec = 0
	CodecMsgpack Codec = 1
	CodecCBOR    Codec = 2
	CodecJSON    Codec = 3
)

// tv is a 64-bit Tagged Value: kind(8) | flags(8) | aux(16) | payload(32).
type tv uint64

func makeTv(kind Kind, flags uint8, aux uint16, payload uint32) tv {
	return tv(uint64(kind)<<56 | uint64(flags)<<48 | uint64(aux)<<32 | uint64(payload))
}

func (t tv) kind() Kind      { return Kind(t >> 56) }
func (t tv) flags() uint8    { return uint8(t >> 48) }
func (t tv) aux() uint16     { return uint16(t >> 32) }
func (t tv) payload() uint32 { return uint32(t) }
func (t tv) owned() bool     { return t.flags()&flagOwned != 0 }
func (t tv) inline() bool    { return t.flags()&flagInlineSmall != 0 }
func (t tv) indirect() bool  { return t.flags()&flagIndirect != 0 }
func (t tv) codec() Codec    { return Codec((t.flags() & flagCodecMask) >> flagCodecShift) }
