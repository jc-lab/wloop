// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! Tagged Value (spec/ABI.md section 2).
//!
//! ```text
//!  63        56 55        48 47                32 31                              0
//! ┌────────────┬────────────┬────────────────────┬─────────────────────────────────┐
//! │ kind (8)   │ flags (8)  │ aux (16)           │ payload (32)                    │
//! └────────────┴────────────┴────────────────────┴─────────────────────────────────┘
//! ```

/// TV kind values (spec 2.1).
pub mod kind {
    pub const UNIT: u8 = 0x00;
    pub const BOOL: u8 = 0x01;
    pub const I32: u8 = 0x02;
    pub const U32: u8 = 0x03;
    pub const F32: u8 = 0x04;
    pub const CHAR: u8 = 0x05;
    pub const I64: u8 = 0x08;
    pub const U64: u8 = 0x09;
    pub const F64: u8 = 0x0A;
    pub const BYTES: u8 = 0x10;
    pub const STRING: u8 = 0x11;
    pub const STRUCT: u8 = 0x12;
    pub const LIST: u8 = 0x13;
    pub const HANDLE: u8 = 0x20;
    pub const PROMISE_G: u8 = 0x30;
    pub const PROMISE_H: u8 = 0x31;
    pub const ERROR: u8 = 0x3F;
}

/// TV flags bits (spec 2.2).
pub mod flag {
    pub const OWNED: u8 = 0x01;
    pub const INDIRECT: u8 = 0x02;
    pub const CODEC_MASK: u8 = 0x1C;
    pub const CODEC_SHIFT: u8 = 2;
    pub const INLINE_SMALL: u8 = 0x20;
}

/// STRUCT codec (flags bits 2–4).
pub mod codec {
    pub const RAW: u8 = 0;
    pub const MSGPACK: u8 = 1;
    pub const CBOR: u8 = 2;
    pub const JSON: u8 = 3;
}

/// Error category (spec 2.5).
pub mod category {
    pub const GUEST: u16 = 0;
    pub const HOST: u16 = 1;
    pub const INVALID_ARGUMENT: u16 = 2;
    pub const CANCELLED: u16 = 3;
    pub const TIMEOUT: u16 = 4;
    pub const OOM: u16 = 5;
    pub const TRAP: u16 = 6;
    pub const DEADLOCK: u16 = 7;
    pub const NOT_FOUND: u16 = 8;
}

/// Maximum length expressible in the short form (spec 2.3).
pub const SHORT_MAX_LEN: usize = 0xFFFF;

/// 64bit Tagged Value.
#[repr(transparent)]
#[derive(Copy, Clone, PartialEq, Eq, Hash, Default)]
pub struct Tv(pub u64);

impl Tv {
    pub const UNIT: Tv = Tv(0);

    #[inline]
    pub const fn new(kind: u8, flags: u8, aux: u16, payload: u32) -> Tv {
        Tv(((kind as u64) << 56) | ((flags as u64) << 48) | ((aux as u64) << 32) | payload as u64)
    }

    /// Creates from a wasm `i64` value (bits unchanged).
    #[inline]
    pub const fn from_raw(raw: i64) -> Tv {
        Tv(raw as u64)
    }

    /// Converts to a wasm `i64` value (bits unchanged).
    #[inline]
    pub const fn to_raw(self) -> i64 {
        self.0 as i64
    }

    #[inline]
    pub const fn kind(self) -> u8 {
        (self.0 >> 56) as u8
    }

    #[inline]
    pub const fn flags(self) -> u8 {
        (self.0 >> 48) as u8
    }

    #[inline]
    pub const fn aux(self) -> u16 {
        (self.0 >> 32) as u16
    }

    #[inline]
    pub const fn payload(self) -> u32 {
        self.0 as u32
    }

    #[inline]
    pub const fn has_flag(self, f: u8) -> bool {
        self.flags() & f != 0
    }

    #[inline]
    pub const fn is_owned(self) -> bool {
        self.has_flag(flag::OWNED)
    }

    #[inline]
    pub const fn codec(self) -> u8 {
        (self.flags() & flag::CODEC_MASK) >> flag::CODEC_SHIFT
    }

    /// Copy with the OWNED flag cleared (for viewing as a borrowed value).
    #[inline]
    pub const fn without_owned(self) -> Tv {
        Tv(self.0 & !((flag::OWNED as u64) << 48))
    }

    #[inline]
    pub const fn with_flags(self, flags: u8) -> Tv {
        Tv((self.0 & !(0xFFu64 << 48)) | ((flags as u64) << 48))
    }

    // ---- constructors that need no memory access ----

    #[inline]
    pub const fn bool(v: bool) -> Tv {
        Tv::new(kind::BOOL, 0, 0, v as u32)
    }

    #[inline]
    pub const fn i32(v: i32) -> Tv {
        Tv::new(kind::I32, 0, 0, v as u32)
    }

    #[inline]
    pub const fn u32(v: u32) -> Tv {
        Tv::new(kind::U32, 0, 0, v)
    }

    #[inline]
    pub fn f32(v: f32) -> Tv {
        Tv::new(kind::F32, 0, 0, v.to_bits())
    }

    #[inline]
    pub const fn char(v: char) -> Tv {
        Tv::new(kind::CHAR, 0, 0, v as u32)
    }

    /// `Some` if representable as INLINE_SMALL.
    #[inline]
    pub const fn i64_inline(v: i64) -> Option<Tv> {
        if v >= i32::MIN as i64 && v <= i32::MAX as i64 {
            Some(Tv::new(kind::I64, flag::INLINE_SMALL, 0, v as i32 as u32))
        } else {
            None
        }
    }

    /// `Some` if representable as INLINE_SMALL.
    #[inline]
    pub const fn u64_inline(v: u64) -> Option<Tv> {
        if v <= u32::MAX as u64 {
            Some(Tv::new(kind::U64, flag::INLINE_SMALL, 0, v as u32))
        } else {
            None
        }
    }

    /// Error without a message (INLINE_SMALL).
    #[inline]
    pub const fn error_inline(category: u16, code: u32) -> Tv {
        Tv::new(kind::ERROR, flag::INLINE_SMALL, category, code)
    }
}

impl core::fmt::Debug for Tv {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        write!(
            f,
            "Tv(kind={:#04x}, flags={:#04x}, aux={}, payload={:#010x})",
            self.kind(),
            self.flags(),
            self.aux(),
            self.payload()
        )
    }
}

/// Long form descriptor (spec 2.3). 8 bytes, 4-aligned.
#[repr(C)]
#[derive(Copy, Clone, Debug, PartialEq, Eq)]
pub struct Slice {
    pub ptr: u32,
    pub len: u32,
}

/// Error record (spec 2.5). 24 bytes, 8-aligned.
#[repr(C)]
#[derive(Copy, Clone, Debug)]
pub struct ErrorRecord {
    pub code: u32,
    pub category: u32,
    pub message: u64,
    pub detail: u64,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn layout_matches_spec_examples() {
        // spec Appendix B
        assert_eq!(Tv::UNIT.0, 0x0000_0000_0000_0000);
        assert_eq!(Tv::bool(true).0, 0x0100_0000_0000_0001);
        assert_eq!(Tv::i32(-1).0, 0x0200_0000_FFFF_FFFF);
        assert_eq!(Tv::f32(1.5).0, 0x0400_0000_3FC0_0000);
        assert_eq!(Tv::i64_inline(-5).unwrap().0, 0x0820_0000_FFFF_FFFB);
        assert_eq!(Tv::new(kind::STRING, flag::OWNED, 2, 0x0011_0000).0, 0x1101_0002_0011_0000);
        assert_eq!(
            Tv::new(kind::BYTES, flag::OWNED | flag::INDIRECT, 0, 0x2000).0,
            0x1003_0000_0000_2000
        );
        assert_eq!(Tv::error_inline(category::GUEST, 7).0, 0x3F20_0000_0000_0007);
    }

    #[test]
    fn field_roundtrip() {
        let tv = Tv::new(0xAB, 0xCD, 0xBEEF, 0xDEAD_BEEF);
        assert_eq!(tv.kind(), 0xAB);
        assert_eq!(tv.flags(), 0xCD);
        assert_eq!(tv.aux(), 0xBEEF);
        assert_eq!(tv.payload(), 0xDEAD_BEEF);
        assert_eq!(Tv::from_raw(tv.to_raw()), tv);
        assert!(tv.to_raw() < 0, "with the top kind bit set, it is negative as a wasm i64");
    }

    #[test]
    fn owned_flag_ops() {
        let tv = Tv::new(kind::STRING, flag::OWNED | flag::INDIRECT, 0, 8);
        assert!(tv.is_owned());
        let b = tv.without_owned();
        assert!(!b.is_owned());
        assert!(b.has_flag(flag::INDIRECT));
        assert_eq!(b.payload(), 8);
    }

    #[test]
    fn inline_limits() {
        assert!(Tv::i64_inline(i32::MAX as i64).is_some());
        assert!(Tv::i64_inline(i32::MIN as i64).is_some());
        assert!(Tv::i64_inline(i32::MAX as i64 + 1).is_none());
        assert!(Tv::i64_inline(i32::MIN as i64 - 1).is_none());
        assert!(Tv::u64_inline(u32::MAX as u64).is_some());
        assert!(Tv::u64_inline(u32::MAX as u64 + 1).is_none());
    }

    #[test]
    fn codec_bits() {
        let tv = Tv::new(kind::STRUCT, codec::JSON << flag::CODEC_SHIFT, 3, 0);
        assert_eq!(tv.codec(), codec::JSON);
    }

    #[test]
    fn record_sizes() {
        assert_eq!(core::mem::size_of::<Slice>(), 8);
        assert_eq!(core::mem::align_of::<Slice>(), 4);
        assert_eq!(core::mem::size_of::<ErrorRecord>(), 24);
        assert_eq!(core::mem::align_of::<ErrorRecord>(), 8);
    }
}
