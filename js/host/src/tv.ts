// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// Tagged Value constants and bit operations (spec/ABI.md chapter 2, appendix A).

export const ABI_VERSION = 1;
export const PAGE = 65536;
export const SHORT_MAX_LEN = 0xffff;

export const Kind = {
  UNIT: 0x00,
  BOOL: 0x01,
  I32: 0x02,
  U32: 0x03,
  F32: 0x04,
  CHAR: 0x05,
  I64: 0x08,
  U64: 0x09,
  F64: 0x0a,
  BYTES: 0x10,
  STRING: 0x11,
  STRUCT: 0x12,
  LIST: 0x13,
  HANDLE: 0x20,
  PROMISE_G: 0x30,
  PROMISE_H: 0x31,
  ERROR: 0x3f,
} as const;

export const Flag = {
  OWNED: 0x01,
  INDIRECT: 0x02,
  CODEC_MASK: 0x1c,
  CODEC_SHIFT: 2,
  INLINE_SMALL: 0x20,
} as const;

export const Codec = {
  RAW: 0,
  MSGPACK: 1,
  CBOR: 2,
  JSON: 3,
} as const;

export const Category = {
  GUEST: 0,
  HOST: 1,
  INVALID_ARGUMENT: 2,
  CANCELLED: 3,
  TIMEOUT: 4,
  OOM: 5,
  TRAP: 6,
  DEADLOCK: 7,
  NOT_FOUND: 8,
} as const;

const CATEGORY_NAMES = Object.fromEntries(Object.entries(Category).map(([k, v]) => [v, k])) as Record<number, string>;
const KIND_NAMES = Object.fromEntries(Object.entries(Kind).map(([k, v]) => [v, k])) as Record<number, string>;

export function categoryName(c: number): string {
  return CATEGORY_NAMES[c] ?? `UNKNOWN(${c})`;
}

export function kindName(k: number): string {
  return KIND_NAMES[k] ?? `UNKNOWN(0x${k.toString(16)})`;
}

/** Builds a TV. The result is an unsigned 64-bit bigint. */
export function makeTv(kind: number, flags: number, aux: number, payload: number): bigint {
  const hi = (((kind & 0xff) << 24) | ((flags & 0xff) << 16) | (aux & 0xffff)) >>> 0;
  return (BigInt(hi) << 32n) | BigInt(payload >>> 0);
}

/** Converts a signed i64 received from wasm to unsigned 64-bit. */
export function fromRaw(raw: bigint): bigint {
  return BigInt.asUintN(64, raw);
}

/** A decomposed TV. */
export interface TvParts {
  kind: number;
  flags: number;
  aux: number;
  payload: number;
}

export function splitTv(tv: bigint): TvParts {
  const hi = Number((tv >> 32n) & 0xffffffffn);
  return {
    kind: hi >>> 24,
    flags: (hi >>> 16) & 0xff,
    aux: hi & 0xffff,
    payload: Number(tv & 0xffffffffn),
  };
}

export function isOwned(tv: bigint): boolean {
  return ((tv >> 48n) & BigInt(Flag.OWNED)) !== 0n;
}
