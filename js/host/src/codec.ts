// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// JS value ⇄ TV conversion (spec/ABI.md chapters 2 and 5).

import { WloopError } from "./errors.ts";
import { Category, Codec, Flag, Kind, SHORT_MAX_LEN, kindName, makeTv, splitTv } from "./tv.ts";

/** Channel through which the codec accesses Guest memory. */
export interface GuestMemory {
  /** Byte view of the current memory (the latest view, valid even after grow). */
  bytes(): Uint8Array;
  /** DataView of the current memory. */
  view(): DataView;
  /** Guest allocator (`wloop_alloc`). Throws an OOM WloopError on failure. */
  alloc(size: number, align: number): number;
  /** `wloop_free(ptr, size, align)`. */
  free(ptr: number, size: number, align: number): void;
  /** `wloop_free_tv`. */
  freeTv(tv: bigint): void;
}

/** A value with an explicit type. Use when a JS number alone is ambiguous about the type. */
export class Typed {
  readonly kind: number;
  readonly value: unknown;
  constructor(kind: number, value: unknown) {
    this.kind = kind;
    this.value = value;
  }
}

/** Encoded data with an attached codec (STRUCT). The JSON codec is converted to a JS object automatically. */
export class WloopStruct {
  readonly codec: number;
  readonly data: Uint8Array;
  constructor(codec: number, data: Uint8Array) {
    this.codec = codec;
    this.data = data;
  }
}

/** Typed constructors. */
export const T = {
  unit: () => new Typed(Kind.UNIT, undefined),
  bool: (v: boolean) => new Typed(Kind.BOOL, v),
  i32: (v: number) => new Typed(Kind.I32, v),
  u32: (v: number) => new Typed(Kind.U32, v),
  f32: (v: number) => new Typed(Kind.F32, v),
  char: (v: string) => new Typed(Kind.CHAR, v),
  i64: (v: bigint | number) => new Typed(Kind.I64, BigInt(v)),
  u64: (v: bigint | number) => new Typed(Kind.U64, BigInt(v)),
  f64: (v: number) => new Typed(Kind.F64, v),
  string: (v: string) => new Typed(Kind.STRING, v),
  bytes: (v: Uint8Array) => new Typed(Kind.BYTES, v),
  list: (v: unknown[]) => new Typed(Kind.LIST, v),
  struct: (codec: number, data: Uint8Array) => new WloopStruct(codec, data),
  json: (v: unknown) => new WloopStruct(Codec.JSON, utf8.encode(JSON.stringify(v))),
};

const utf8 = new TextEncoder();
const utf8Strict = new TextDecoder("utf-8", { fatal: true });

const I32_MIN = -(2 ** 31);
const I32_MAX = 2 ** 31 - 1;
const U32_MAX = 2 ** 32 - 1;
const I64_MIN = -(1n << 63n);
const I64_MAX = (1n << 63n) - 1n;
const U64_MAX = (1n << 64n) - 1n;

const bad = (msg: string) => WloopError.invalidArgument(msg);

// ---------------------------------------------------------------------------
// Encoding (Host → Guest, OWNED)
// ---------------------------------------------------------------------------

/** Encodes a JS value as an OWNED TV. On failure, frees any memory allocated so far and throws. */
export function encode(mem: GuestMemory, value: unknown): bigint {
  if (value instanceof Typed) return encodeTyped(mem, value.kind, value.value);
  if (value === undefined || value === null) return 0n;
  switch (typeof value) {
    case "boolean":
      return makeTv(Kind.BOOL, 0, 0, value ? 1 : 0);
    case "number":
      return encodeNumber(mem, value);
    case "bigint":
      if (value < I64_MIN || value > U64_MAX) throw bad(`bigint ${value} does not fit in 64 bits`);
      return value <= I64_MAX ? encodeI64(mem, Kind.I64, value) : encodeI64(mem, Kind.U64, value);
    case "string":
      return encodeBytes(mem, Kind.STRING, 0, utf8.encode(value));
  }
  if (value instanceof Uint8Array) return encodeBytes(mem, Kind.BYTES, 0, value);
  if (value instanceof ArrayBuffer) return encodeBytes(mem, Kind.BYTES, 0, new Uint8Array(value));
  if (ArrayBuffer.isView(value)) {
    return encodeBytes(mem, Kind.BYTES, 0, new Uint8Array(value.buffer, value.byteOffset, value.byteLength));
  }
  if (Array.isArray(value)) return encodeList(mem, value);
  if (value instanceof WloopStruct) return encodeStruct(mem, value);
  if (value instanceof WloopError) return encodeError(mem, value);
  if (typeof value === "object" && (Object.getPrototypeOf(value) === Object.prototype || Object.getPrototypeOf(value) === null)) {
    return encodeStruct(mem, T.json(value));
  }
  throw bad(`cannot encode value of type ${typeof value === "object" ? (value as object).constructor?.name : typeof value}`);
}

function encodeNumber(mem: GuestMemory, v: number): bigint {
  if (Number.isInteger(v)) {
    if (v >= I32_MIN && v <= I32_MAX) return makeTv(Kind.I32, 0, 0, v | 0);
    if (v >= 0 && v <= U32_MAX) return makeTv(Kind.U32, 0, 0, v >>> 0);
    if (Number.isSafeInteger(v)) return encodeI64(mem, Kind.I64, BigInt(v));
  }
  return encodeF64(mem, v);
}

function encodeTyped(mem: GuestMemory, kind: number, v: unknown): bigint {
  const num = (min: number, max: number) => {
    if (typeof v !== "number" || !Number.isInteger(v) || v < min || v > max) throw bad(`${kindName(kind)}: invalid value ${String(v)}`);
    return v;
  };
  switch (kind) {
    case Kind.UNIT:
      return 0n;
    case Kind.BOOL:
      return makeTv(Kind.BOOL, 0, 0, v ? 1 : 0);
    case Kind.I32:
      return makeTv(Kind.I32, 0, 0, num(I32_MIN, I32_MAX) | 0);
    case Kind.U32:
      return makeTv(Kind.U32, 0, 0, num(0, U32_MAX) >>> 0);
    case Kind.F32: {
      if (typeof v !== "number") throw bad("F32: expected a number");
      const dv = new DataView(new ArrayBuffer(4));
      dv.setFloat32(0, v, true);
      return makeTv(Kind.F32, 0, 0, dv.getUint32(0, true));
    }
    case Kind.CHAR: {
      const cp = typeof v === "string" ? v.codePointAt(0) : undefined;
      if (cp === undefined || String.fromCodePoint(cp) !== v) throw bad("CHAR: expected a single code point string");
      return makeTv(Kind.CHAR, 0, 0, cp);
    }
    case Kind.I64:
    case Kind.U64: {
      const b = v as bigint;
      if (kind === Kind.I64 ? b < I64_MIN || b > I64_MAX : b < 0n || b > U64_MAX) throw bad(`${kindName(kind)}: ${b} out of range`);
      return encodeI64(mem, kind, b);
    }
    case Kind.F64:
      if (typeof v !== "number") throw bad("F64: expected a number");
      return encodeF64(mem, v);
    case Kind.STRING:
      if (typeof v !== "string") throw bad("STRING: expected a string");
      return encodeBytes(mem, Kind.STRING, 0, utf8.encode(v));
    case Kind.BYTES:
      if (!(v instanceof Uint8Array)) throw bad("BYTES: expected a Uint8Array");
      return encodeBytes(mem, Kind.BYTES, 0, v);
    case Kind.LIST:
      if (!Array.isArray(v)) throw bad("LIST: expected an array");
      return encodeList(mem, v);
  }
  throw bad(`cannot encode kind ${kindName(kind)}`);
}

function encodeI64(mem: GuestMemory, kind: number, v: bigint): bigint {
  if (kind === Kind.I64 && v >= BigInt(I32_MIN) && v <= BigInt(I32_MAX)) {
    return makeTv(Kind.I64, Flag.INLINE_SMALL, 0, Number(v) | 0);
  }
  if (kind === Kind.U64 && v >= 0n && v <= BigInt(U32_MAX)) {
    return makeTv(Kind.U64, Flag.INLINE_SMALL, 0, Number(v) >>> 0);
  }
  const p = mem.alloc(8, 8);
  mem.view().setBigUint64(p, BigInt.asUintN(64, v), true);
  return makeTv(kind, Flag.OWNED, 0, p);
}

function encodeF64(mem: GuestMemory, v: number): bigint {
  const p = mem.alloc(8, 8);
  mem.view().setFloat64(p, v, true);
  return makeTv(Kind.F64, Flag.OWNED, 0, p);
}

/** (ptr, len) in short/long form. Allocates a new long-form descriptor. */
function ptrLenTv(mem: GuestMemory, kind: number, flags: number, ptr: number, len: number): bigint {
  if (len === 0) return makeTv(kind, flags, 0, 0);
  if (len <= SHORT_MAX_LEN) return makeTv(kind, flags, len, ptr);
  const d = mem.alloc(8, 4);
  const dv = mem.view();
  dv.setUint32(d, ptr, true);
  dv.setUint32(d + 4, len, true);
  return makeTv(kind, flags | Flag.INDIRECT, 0, d);
}

function encodeBytes(mem: GuestMemory, kind: number, extraFlags: number, data: Uint8Array): bigint {
  const len = data.length;
  const flags = Flag.OWNED | extraFlags;
  if (len === 0) return makeTv(kind, flags, 0, 0);
  const p = mem.alloc(len, 1);
  mem.bytes().set(data, p);
  try {
    return ptrLenTv(mem, kind, flags, p, len);
  } catch (e) {
    mem.free(p, len, 1); // descriptor allocation failed: free only the data
    throw e;
  }
}

function encodeStruct(mem: GuestMemory, s: WloopStruct): bigint {
  return encodeBytes(mem, Kind.STRUCT, (s.codec & 7) << Flag.CODEC_SHIFT, s.data);
}

function encodeList(mem: GuestMemory, items: unknown[]): bigint {
  const n = items.length;
  if (n === 0) return makeTv(Kind.LIST, Flag.OWNED, 0, 0);
  const done: bigint[] = [];
  try {
    for (const it of items) done.push(encode(mem, it));
    const p = mem.alloc(n * 8, 8);
    const dv = mem.view();
    for (let i = 0; i < n; i++) dv.setBigUint64(p + i * 8, done[i], true);
    let tv: bigint;
    try {
      tv = ptrLenTv(mem, Kind.LIST, Flag.OWNED, p, n);
    } catch (e) {
      mem.free(p, n * 8, 8);
      throw e;
    }
    done.length = 0;
    return tv;
  } finally {
    for (const t of done) mem.freeTv(t); // only left over on failure
  }
}

/** ERROR TV. Uses no memory if there is neither a message nor detail. */
export function encodeError(mem: GuestMemory, e: WloopError): bigint {
  const msg = e.wireMessage;
  if (msg === undefined && e.detail === undefined) return errorInline(e.category, e.code);
  const message = msg === undefined ? UNIT_TV : encodeBytes(mem, Kind.STRING, 0, utf8.encode(msg));
  let detail = UNIT_TV;
  let rec: number;
  try {
    if (e.detail !== undefined) detail = encode(mem, e.detail);
    rec = mem.alloc(24, 8);
  } catch (err) {
    mem.freeTv(message);
    mem.freeTv(detail);
    throw err;
  }
  const dv = mem.view();
  dv.setUint32(rec, e.code >>> 0, true);
  dv.setUint32(rec + 4, e.category >>> 0, true);
  dv.setBigUint64(rec + 8, message, true);
  dv.setBigUint64(rec + 16, detail, true);
  return makeTv(Kind.ERROR, Flag.OWNED, e.category, rec);
}

const UNIT_TV = 0n;

/** ERROR TV that uses no memory (can be built even under OOM). */
export function errorInline(category: number, code: number): bigint {
  return makeTv(Kind.ERROR, Flag.INLINE_SMALL, category, code);
}

// ---------------------------------------------------------------------------
// Decoding (Guest → Host). Always copies and never frees memory.
// ---------------------------------------------------------------------------

/**
 * Decodes a TV into a JS value. ERROR TVs are returned as WloopError objects, not thrown.
 * Does not touch Guest memory (the caller frees it with `freeTv`).
 */
export function decode(mem: GuestMemory, tv: bigint): unknown {
  const { kind, flags, aux, payload } = splitTv(tv);
  const inline = (flags & Flag.INLINE_SMALL) !== 0;
  switch (kind) {
    case Kind.UNIT:
      return undefined;
    case Kind.BOOL:
      if (payload > 1) throw bad(`invalid BOOL payload ${payload}`);
      return payload === 1;
    case Kind.I32:
      return payload | 0;
    case Kind.U32:
      return payload >>> 0;
    case Kind.F32: {
      const dv = new DataView(new ArrayBuffer(4));
      dv.setUint32(0, payload, true);
      return dv.getFloat32(0, true);
    }
    case Kind.CHAR:
      if (payload > 0x10ffff || (payload >= 0xd800 && payload <= 0xdfff)) throw bad(`invalid CHAR ${payload}`);
      return String.fromCodePoint(payload);
    case Kind.I64:
      return inline ? BigInt(payload | 0) : mem.view().getBigInt64(payload, true);
    case Kind.U64:
      return inline ? BigInt(payload >>> 0) : mem.view().getBigUint64(payload, true);
    case Kind.F64:
      return mem.view().getFloat64(payload, true);
    case Kind.BYTES:
      return readBytes(mem, flags, aux, payload).slice();
    case Kind.STRING:
      try {
        return utf8Strict.decode(readBytes(mem, flags, aux, payload));
      } catch {
        throw bad("STRING is not valid UTF-8");
      }
    case Kind.STRUCT: {
      const codec = (flags & Flag.CODEC_MASK) >> Flag.CODEC_SHIFT;
      const data = readBytes(mem, flags, aux, payload);
      if (codec === Codec.JSON) {
        try {
          return JSON.parse(utf8Strict.decode(data));
        } catch (e) {
          throw bad(`invalid JSON STRUCT: ${(e as Error).message}`);
        }
      }
      return new WloopStruct(codec, data.slice());
    }
    case Kind.LIST: {
      const [p, n] = ptrLen(mem, flags, aux, payload);
      const out = new Array<unknown>(n);
      for (let i = 0; i < n; i++) out[i] = decode(mem, mem.view().getBigUint64(p + i * 8, true));
      return out;
    }
    case Kind.ERROR:
      return decodeError(mem, inline, aux, payload);
  }
  throw bad(`unsupported TV kind ${kindName(kind)}`);
}

function decodeError(mem: GuestMemory, inline: boolean, category: number, payload: number): WloopError {
  if (inline) return new WloopError(category, payload);
  const dv = mem.view();
  const code = dv.getUint32(payload, true);
  const msgTv = dv.getBigUint64(payload + 8, true);
  const msg = splitTv(msgTv).kind === Kind.STRING ? (decode(mem, msgTv) as string) : undefined;
  const detailTv = dv.getBigUint64(payload + 16, true);
  const detail = splitTv(detailTv).kind === Kind.UNIT ? undefined : decode(mem, detailTv);
  return new WloopError(category, code, msg, { detail });
}

function ptrLen(mem: GuestMemory, flags: number, aux: number, payload: number): [number, number] {
  if (flags & Flag.INDIRECT) {
    const dv = mem.view();
    return [dv.getUint32(payload, true), dv.getUint32(payload + 4, true)];
  }
  return [payload, aux];
}

/** View into Guest memory (not a copy). */
function readBytes(mem: GuestMemory, flags: number, aux: number, payload: number): Uint8Array {
  const [p, n] = ptrLen(mem, flags, aux, payload);
  if (n === 0) return new Uint8Array(0);
  const b = mem.bytes();
  if (p + n > b.length) throw bad(`slice [${p}, ${p + n}) is out of bounds`);
  return b.subarray(p, p + n);
}

/** ERROR TV for returning a HOST error to the Guest. Falls back to the memory-free form if even encoding fails. */
export function encodeHostError(mem: GuestMemory, e: unknown): bigint {
  const err = WloopError.fromHost(e);
  try {
    return encodeError(mem, err);
  } catch {
    return errorInline(err.category === Category.OOM ? Category.OOM : err.category, err.code);
  }
}
