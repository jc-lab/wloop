// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! Rust value ⇄ TV conversion (spec/ABI.md sections 2 and 5).
//!
//! - [`IntoTv`]: passes a value as an **OWNED** TV (export return values). The receiver frees it.
//! - [`FromTv`]: takes a TV and turns it into a value (export arguments, import return values). If OWNED it takes ownership,
//!   and frees the memory held by the TV even on failure.
//! - [`AsTv`]: passes a value as a **borrowed** TV (import arguments). Valid only while the returned [`BorrowedTv`] is alive.
//!
//! Addresses are wasm32 linear memory addresses (u32). Paths that read memory are only meaningful on wasm.

use crate::error::Error;
use crate::tv::{category, codec, flag, kind, ErrorRecord, Slice, Tv, SHORT_MAX_LEN};
use std::alloc::{dealloc, Layout};
use std::marker::PhantomData;
use std::mem::ManuallyDrop;

// ---------------------------------------------------------------------------
// Low-level memory helpers
// ---------------------------------------------------------------------------

#[inline]
fn addr<T>(p: u32) -> *mut T {
    p as usize as *mut T
}

#[inline]
fn ptr_u32<T>(p: *const T) -> u32 {
    p as usize as u32
}

#[inline]
unsafe fn free_block(p: u32, size: usize, align: usize) {
    if p != 0 && size != 0 {
        unsafe { dealloc(addr(p), Layout::from_size_align_unchecked(size, align)) }
    }
}

/// Builds a short/long form TV from `(ptr, len)`. Allocates a new descriptor for the long form.
fn ptr_len_tv(k: u8, flags: u8, ptr: u32, len: usize) -> Tv {
    if len == 0 {
        Tv::new(k, flags, 0, 0)
    } else if len <= SHORT_MAX_LEN {
        Tv::new(k, flags, len as u16, ptr)
    } else {
        let d = Box::into_raw(Box::new(Slice { ptr, len: len as u32 }));
        Tv::new(k, flags | flag::INDIRECT, 0, ptr_u32(d))
    }
}

/// `(ptr, len)` of a variable-length TV.
fn slice_of(tv: Tv) -> (u32, usize) {
    if tv.has_flag(flag::INDIRECT) {
        let d = unsafe { addr::<Slice>(tv.payload()).read() };
        (d.ptr, d.len as usize)
    } else {
        (tv.payload(), tv.aux() as usize)
    }
}

/// Frees the long form descriptor of an OWNED variable-length TV.
unsafe fn free_descriptor(tv: Tv) {
    if tv.is_owned() && tv.has_flag(flag::INDIRECT) {
        unsafe { free_block(tv.payload(), 8, 4) }
    }
}

/// If the outer value is borrowed, the inner values are treated as borrowed too.
#[inline]
fn inner(outer: Tv, inner: u64) -> Tv {
    let t = Tv(inner);
    if outer.is_owned() { t } else { t.without_owned() }
}

/// Recursively frees the memory held by an OWNED TV (export `wloop_free_tv`).
pub fn free_tv(tv: Tv) {
    if !tv.is_owned() {
        return;
    }
    unsafe {
        match tv.kind() {
            kind::I64 | kind::U64 if !tv.has_flag(flag::INLINE_SMALL) => free_block(tv.payload(), 8, 8),
            kind::F64 => free_block(tv.payload(), 8, 8),
            kind::BYTES | kind::STRING | kind::STRUCT => {
                let (p, len) = slice_of(tv);
                free_block(p, len, 1);
                free_descriptor(tv);
            }
            kind::LIST => {
                let (p, n) = slice_of(tv);
                for i in 0..n {
                    free_tv(Tv(addr::<u64>(p).add(i).read()));
                }
                free_block(p, n * 8, 8);
                free_descriptor(tv);
            }
            kind::ERROR if !tv.has_flag(flag::INLINE_SMALL) => {
                let r = addr::<ErrorRecord>(tv.payload()).read();
                free_tv(Tv(r.message));
                free_tv(Tv(r.detail));
                free_block(tv.payload(), 24, 8);
            }
            _ => {}
        }
    }
}

/// Takes the bytes of a variable-length TV. If OWNED, takes over the buffer without copying.
fn take_bytes(tv: Tv) -> Vec<u8> {
    let (p, len) = slice_of(tv);
    unsafe { free_descriptor(tv) };
    if len == 0 {
        Vec::new()
    } else if tv.is_owned() {
        // spec 2.3: an OWNED buffer is exactly a (len, 1) block.
        unsafe { Vec::from_raw_parts(addr(p), len, len) }
    } else {
        unsafe { std::slice::from_raw_parts(addr::<u8>(p), len) }.to_vec()
    }
}

/// Passes OWNED bytes as a TV (after shrinking capacity to len).
fn bytes_into_tv(k: u8, extra_flags: u8, mut v: Vec<u8>) -> Tv {
    if v.is_empty() {
        return Tv::new(k, flag::OWNED | extra_flags, 0, 0);
    }
    v.shrink_to_fit();
    debug_assert_eq!(v.capacity(), v.len());
    let mut v = ManuallyDrop::new(v);
    ptr_len_tv(k, flag::OWNED | extra_flags, ptr_u32(v.as_mut_ptr()), v.len())
}

fn kind_name(k: u8) -> &'static str {
    match k {
        kind::UNIT => "UNIT",
        kind::BOOL => "BOOL",
        kind::I32 => "I32",
        kind::U32 => "U32",
        kind::F32 => "F32",
        kind::CHAR => "CHAR",
        kind::I64 => "I64",
        kind::U64 => "U64",
        kind::F64 => "F64",
        kind::BYTES => "BYTES",
        kind::STRING => "STRING",
        kind::STRUCT => "STRUCT",
        kind::LIST => "LIST",
        kind::HANDLE => "HANDLE",
        kind::PROMISE_G => "PROMISE_G",
        kind::PROMISE_H => "PROMISE_H",
        kind::ERROR => "ERROR",
        _ => "?",
    }
}

/// For a TV other than expected. If it was an ERROR, that error is returned as is.
fn mismatch(tv: Tv, expected: &str) -> Error {
    if tv.kind() == kind::ERROR {
        return Error::from_tv(tv).unwrap_or_else(|e| e);
    }
    free_tv(tv);
    Error::invalid_argument(format!("expected {expected}, got {}", kind_name(tv.kind())))
}

/// Reads an 8-byte Box value and frees it if OWNED.
fn take_box(tv: Tv) -> u64 {
    unsafe {
        let v = addr::<u64>(tv.payload()).read();
        if tv.is_owned() {
            free_block(tv.payload(), 8, 8);
        }
        v
    }
}

fn read_int(tv: Tv, expected: &str) -> Result<i128, Error> {
    let inline = tv.has_flag(flag::INLINE_SMALL);
    Ok(match tv.kind() {
        kind::I32 => tv.payload() as i32 as i128,
        kind::U32 => tv.payload() as i128,
        kind::I64 if inline => tv.payload() as i32 as i128,
        kind::I64 => take_box(tv) as i64 as i128,
        kind::U64 if inline => tv.payload() as i128,
        kind::U64 => take_box(tv) as i128,
        _ => return Err(mismatch(tv, expected)),
    })
}

fn read_f64(tv: Tv) -> Result<f64, Error> {
    match tv.kind() {
        kind::F32 => Ok(f32::from_bits(tv.payload()) as f64),
        kind::F64 => Ok(f64::from_bits(take_box(tv))),
        kind::I32 | kind::U32 | kind::I64 | kind::U64 => {
            let v = read_int(tv, "f64")?;
            if v.unsigned_abs() <= 1u128 << 53 {
                Ok(v as f64)
            } else {
                Err(Error::invalid_argument(format!("integer {v} is not exactly representable as f64")))
            }
        }
        _ => Err(mismatch(tv, "f64")),
    }
}

fn read_f32(tv: Tv) -> Result<f32, Error> {
    match tv.kind() {
        kind::F32 => Ok(f32::from_bits(tv.payload())),
        kind::F64 => Ok(f64::from_bits(take_box(tv)) as f32),
        kind::I32 | kind::U32 | kind::I64 | kind::U64 => {
            let v = read_int(tv, "f32")?;
            let f = v as f32;
            if f as i128 == v {
                Ok(f)
            } else {
                Err(Error::invalid_argument(format!("integer {v} is not exactly representable as f32")))
            }
        }
        _ => Err(mismatch(tv, "f32")),
    }
}

// ---------------------------------------------------------------------------
// IntoTv: encoding that transfers ownership
// ---------------------------------------------------------------------------

/// Converts a value into an OWNED TV. The receiver (Host) frees it with `wloop_free_tv`.
pub trait IntoTv {
    fn into_tv(self) -> Tv;
}

/// Converts a TV into a value. This function is responsible for the TV's memory regardless of success or failure.
pub trait FromTv: Sized {
    fn from_tv(tv: Tv) -> Result<Self, Error>;
}

impl IntoTv for Tv {
    fn into_tv(self) -> Tv {
        self
    }
}

impl FromTv for Tv {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        Ok(tv)
    }
}

impl IntoTv for () {
    fn into_tv(self) -> Tv {
        Tv::UNIT
    }
}

impl FromTv for () {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        match tv.kind() {
            kind::UNIT => Ok(()),
            _ => Err(mismatch(tv, "UNIT")),
        }
    }
}

impl IntoTv for bool {
    fn into_tv(self) -> Tv {
        Tv::bool(self)
    }
}

impl FromTv for bool {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        match (tv.kind(), tv.payload()) {
            (kind::BOOL, 0) => Ok(false),
            (kind::BOOL, 1) => Ok(true),
            (kind::BOOL, v) => Err(Error::invalid_argument(format!("invalid BOOL payload {v}"))),
            _ => Err(mismatch(tv, "BOOL")),
        }
    }
}

impl IntoTv for char {
    fn into_tv(self) -> Tv {
        Tv::char(self)
    }
}

impl FromTv for char {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        match tv.kind() {
            kind::CHAR => char::from_u32(tv.payload())
                .ok_or_else(|| Error::invalid_argument(format!("invalid CHAR {:#x}", tv.payload()))),
            _ => Err(mismatch(tv, "CHAR")),
        }
    }
}

macro_rules! small_int {
    ($($t:ty => $ctor:ident),*) => {$(
        impl IntoTv for $t {
            #[inline]
            fn into_tv(self) -> Tv { Tv::$ctor(self as _) }
        }
    )*};
}
small_int!(i8 => i32, i16 => i32, i32 => i32, u16 => u32, u32 => u32);

macro_rules! int_from_tv {
    ($($t:ty),*) => {$(
        impl FromTv for $t {
            fn from_tv(tv: Tv) -> Result<Self, Error> {
                let v = read_int(tv, stringify!($t))?;
                <$t>::try_from(v).map_err(|_| Error::invalid_argument(
                    format!("{v} is out of range for {}", stringify!($t))))
            }
        }
    )*};
}
int_from_tv!(i8, i16, i32, i64, isize, u16, u32, u64, usize);

impl IntoTv for i64 {
    fn into_tv(self) -> Tv {
        Tv::i64_inline(self).unwrap_or_else(|| {
            let b = Box::into_raw(Box::new(self as u64));
            Tv::new(kind::I64, flag::OWNED, 0, ptr_u32(b))
        })
    }
}

impl IntoTv for u64 {
    fn into_tv(self) -> Tv {
        Tv::u64_inline(self).unwrap_or_else(|| {
            let b = Box::into_raw(Box::new(self));
            Tv::new(kind::U64, flag::OWNED, 0, ptr_u32(b))
        })
    }
}

impl IntoTv for isize {
    fn into_tv(self) -> Tv {
        (self as i64).into_tv()
    }
}

impl IntoTv for usize {
    fn into_tv(self) -> Tv {
        (self as u64).into_tv()
    }
}

impl IntoTv for f32 {
    fn into_tv(self) -> Tv {
        Tv::f32(self)
    }
}

impl FromTv for f32 {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        read_f32(tv)
    }
}

impl IntoTv for f64 {
    fn into_tv(self) -> Tv {
        let b = Box::into_raw(Box::new(self.to_bits()));
        Tv::new(kind::F64, flag::OWNED, 0, ptr_u32(b))
    }
}

impl FromTv for f64 {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        read_f64(tv)
    }
}

impl IntoTv for String {
    fn into_tv(self) -> Tv {
        bytes_into_tv(kind::STRING, 0, self.into_bytes())
    }
}

impl IntoTv for &str {
    fn into_tv(self) -> Tv {
        self.to_owned().into_tv()
    }
}

impl FromTv for String {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        if tv.kind() != kind::STRING {
            return Err(mismatch(tv, "STRING"));
        }
        String::from_utf8(take_bytes(tv)).map_err(|_| Error::invalid_argument("STRING is not valid UTF-8"))
    }
}

impl IntoTv for Vec<u8> {
    fn into_tv(self) -> Tv {
        bytes_into_tv(kind::BYTES, 0, self)
    }
}

impl IntoTv for &[u8] {
    fn into_tv(self) -> Tv {
        self.to_vec().into_tv()
    }
}

impl FromTv for Vec<u8> {
    /// Takes the raw bytes of BYTES, STRING, or STRUCT.
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        match tv.kind() {
            kind::BYTES | kind::STRING | kind::STRUCT => Ok(take_bytes(tv)),
            _ => Err(mismatch(tv, "BYTES")),
        }
    }
}

/// Encoded data with a codec (STRUCT).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Struct {
    pub codec: u8,
    pub data: Vec<u8>,
}

impl Struct {
    pub fn json(s: impl Into<String>) -> Self {
        Struct { codec: codec::JSON, data: s.into().into_bytes() }
    }

    pub fn msgpack(data: Vec<u8>) -> Self {
        Struct { codec: codec::MSGPACK, data }
    }

    /// As a string if the codec is JSON.
    pub fn as_json(&self) -> Option<&str> {
        if self.codec == codec::JSON { std::str::from_utf8(&self.data).ok() } else { None }
    }
}

impl IntoTv for Struct {
    fn into_tv(self) -> Tv {
        bytes_into_tv(kind::STRUCT, (self.codec & 7) << flag::CODEC_SHIFT, self.data)
    }
}

impl FromTv for Struct {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        if tv.kind() != kind::STRUCT {
            return Err(mismatch(tv, "STRUCT"));
        }
        let codec = tv.codec();
        Ok(Struct { codec, data: take_bytes(tv) })
    }
}

impl<T: IntoTv> IntoTv for Option<T> {
    fn into_tv(self) -> Tv {
        match self {
            None => Tv::UNIT,
            Some(v) => v.into_tv(),
        }
    }
}

impl<T: FromTv> FromTv for Option<T> {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        if tv.kind() == kind::UNIT { Ok(None) } else { T::from_tv(tv).map(Some) }
    }
}

impl IntoTv for Error {
    fn into_tv(self) -> Tv {
        if self.message.is_none() && self.detail.is_none() {
            return Tv::error_inline(self.category, self.code);
        }
        let rec = Box::into_raw(Box::new(ErrorRecord {
            code: self.code,
            category: self.category as u32,
            message: self.message.into_tv().0,
            detail: self.detail.into_tv().0,
        }));
        Tv::new(kind::ERROR, flag::OWNED, self.category, ptr_u32(rec))
    }
}

impl FromTv for Error {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        if tv.kind() != kind::ERROR {
            free_tv(tv);
            return Err(Error::invalid_argument(format!("expected ERROR, got {}", kind_name(tv.kind()))));
        }
        if tv.has_flag(flag::INLINE_SMALL) {
            return Ok(Error::code_only(tv.aux(), tv.payload()));
        }
        let r = unsafe { addr::<ErrorRecord>(tv.payload()).read() };
        let message = Option::<String>::from_tv(inner(tv, r.message)).unwrap_or(None);
        // Only STRUCT detail is kept (it is what Error can carry); any other kind is freed.
        let detail = inner(tv, r.detail);
        let detail = if detail.kind() == kind::STRUCT {
            Struct::from_tv(detail).ok()
        } else {
            free_tv(detail);
            None
        };
        if tv.is_owned() {
            unsafe { free_block(tv.payload(), 24, 8) };
        }
        Ok(Error { category: tv.aux(), code: r.code, message, detail })
    }
}

impl<T: IntoTv, E: Into<Error>> IntoTv for Result<T, E> {
    fn into_tv(self) -> Tv {
        match self {
            Ok(v) => v.into_tv(),
            Err(e) => e.into().into_tv(),
        }
    }
}

/// Decodes an ERROR TV as `Ok(Err(e))` and anything else as `T`.
impl<T: FromTv> FromTv for Result<T, Error> {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        if tv.kind() == kind::ERROR {
            Ok(Err(Error::from_tv(tv)?))
        } else {
            T::from_tv(tv).map(Ok)
        }
    }
}

impl<T: IntoTv> IntoTv for Vec<T> {
    fn into_tv(self) -> Tv {
        let n = self.len();
        if n == 0 {
            return Tv::new(kind::LIST, flag::OWNED, 0, 0);
        }
        let arr: Box<[u64]> = self.into_iter().map(|v| v.into_tv().0).collect();
        let p = Box::into_raw(arr) as *mut u64;
        ptr_len_tv(kind::LIST, flag::OWNED, ptr_u32(p), n)
    }
}

impl<T: FromTv> FromTv for Vec<T> {
    fn from_tv(tv: Tv) -> Result<Self, Error> {
        if tv.kind() != kind::LIST {
            return Err(mismatch(tv, "LIST"));
        }
        let (p, n) = slice_of(tv);
        let mut out = Vec::with_capacity(n);
        let mut err = None;
        for i in 0..n {
            let e = inner(tv, unsafe { addr::<u64>(p).add(i).read() });
            if err.is_some() {
                free_tv(e); // the remaining elements must be freed even if an earlier one failed
                continue;
            }
            match T::from_tv(e) {
                Ok(v) => out.push(v),
                Err(x) => err = Some(Error::invalid_argument(format!("list element {i}: {x}"))),
            }
        }
        if tv.is_owned() {
            unsafe {
                free_block(p, n * 8, 8);
                free_descriptor(tv);
            }
        }
        match err {
            Some(e) => Err(e),
            None => Ok(out),
        }
    }
}

// ---------------------------------------------------------------------------
// AsTv: borrowing encoding (import arguments)
// ---------------------------------------------------------------------------

enum Keep<'a> {
    Nothing,
    Word(#[allow(dead_code)] Box<u64>),
    Slice(#[allow(dead_code)] Box<Slice>),
    List {
        _arr: Box<[u64]>,
        _children: Vec<BorrowedTv<'a>>,
        _desc: Option<Box<Slice>>,
    },
}

/// A borrowed TV. The memory the TV points to is valid while this value is alive.
pub struct BorrowedTv<'a> {
    tv: Tv,
    _keep: Keep<'a>,
    _p: PhantomData<&'a ()>,
}

impl<'a> BorrowedTv<'a> {
    #[inline]
    pub fn inline(tv: Tv) -> Self {
        BorrowedTv { tv, _keep: Keep::Nothing, _p: PhantomData }
    }

    #[inline]
    pub fn tv(&self) -> Tv {
        self.tv
    }

    #[inline]
    pub fn raw(&self) -> i64 {
        self.tv.to_raw()
    }

    fn word(k: u8, v: u64) -> Self {
        let b = Box::new(v);
        let tv = Tv::new(k, 0, 0, ptr_u32(&*b));
        BorrowedTv { tv, _keep: Keep::Word(b), _p: PhantomData }
    }

    fn bytes(k: u8, flags: u8, data: &'a [u8]) -> Self {
        let (ptr, len) = (ptr_u32(data.as_ptr()), data.len());
        if len == 0 {
            Self::inline(Tv::new(k, flags, 0, 0))
        } else if len <= SHORT_MAX_LEN {
            Self::inline(Tv::new(k, flags, len as u16, ptr))
        } else {
            let d = Box::new(Slice { ptr, len: len as u32 });
            let tv = Tv::new(k, flags | flag::INDIRECT, 0, ptr_u32(&*d));
            BorrowedTv { tv, _keep: Keep::Slice(d), _p: PhantomData }
        }
    }
}

/// Passes a value as a borrowed TV.
pub trait AsTv {
    fn as_tv(&self) -> BorrowedTv<'_>;
}

impl<T: AsTv + ?Sized> AsTv for &T {
    fn as_tv(&self) -> BorrowedTv<'_> {
        (**self).as_tv()
    }
}

impl AsTv for Tv {
    fn as_tv(&self) -> BorrowedTv<'_> {
        BorrowedTv::inline(self.without_owned())
    }
}

macro_rules! as_tv_inline {
    ($($t:ty),*) => {$(
        impl AsTv for $t {
            #[inline]
            fn as_tv(&self) -> BorrowedTv<'_> { BorrowedTv::inline((*self).into_tv()) }
        }
    )*};
}
as_tv_inline!((), bool, char, i8, i16, i32, u16, u32, f32);

impl AsTv for i64 {
    fn as_tv(&self) -> BorrowedTv<'_> {
        match Tv::i64_inline(*self) {
            Some(tv) => BorrowedTv::inline(tv),
            None => BorrowedTv::word(kind::I64, *self as u64),
        }
    }
}

impl AsTv for u64 {
    fn as_tv(&self) -> BorrowedTv<'_> {
        match Tv::u64_inline(*self) {
            Some(tv) => BorrowedTv::inline(tv),
            None => BorrowedTv::word(kind::U64, *self),
        }
    }
}

impl AsTv for f64 {
    fn as_tv(&self) -> BorrowedTv<'_> {
        BorrowedTv::word(kind::F64, self.to_bits())
    }
}

impl AsTv for str {
    fn as_tv(&self) -> BorrowedTv<'_> {
        BorrowedTv::bytes(kind::STRING, 0, self.as_bytes())
    }
}

impl AsTv for String {
    fn as_tv(&self) -> BorrowedTv<'_> {
        self.as_str().as_tv()
    }
}

impl AsTv for [u8] {
    fn as_tv(&self) -> BorrowedTv<'_> {
        BorrowedTv::bytes(kind::BYTES, 0, self)
    }
}

impl AsTv for Vec<u8> {
    fn as_tv(&self) -> BorrowedTv<'_> {
        self.as_slice().as_tv()
    }
}

impl AsTv for Struct {
    fn as_tv(&self) -> BorrowedTv<'_> {
        BorrowedTv::bytes(kind::STRUCT, (self.codec & 7) << flag::CODEC_SHIFT, &self.data)
    }
}

impl<T: AsTv> AsTv for Option<T> {
    fn as_tv(&self) -> BorrowedTv<'_> {
        match self {
            None => BorrowedTv::inline(Tv::UNIT),
            Some(v) => v.as_tv(),
        }
    }
}

impl<'a> BorrowedTv<'a> {
    /// Builds a LIST from borrowed elements.
    pub fn list(children: Vec<BorrowedTv<'a>>) -> Self {
        let n = children.len();
        if n == 0 {
            return BorrowedTv::inline(Tv::new(kind::LIST, 0, 0, 0));
        }
        let arr: Box<[u64]> = children.iter().map(|c| c.tv.0).collect();
        let ptr = ptr_u32(arr.as_ptr());
        let (tv, desc) = if n <= SHORT_MAX_LEN {
            (Tv::new(kind::LIST, 0, n as u16, ptr), None)
        } else {
            let d = Box::new(Slice { ptr, len: n as u32 });
            (Tv::new(kind::LIST, flag::INDIRECT, 0, ptr_u32(&*d)), Some(d))
        };
        BorrowedTv { tv, _keep: Keep::List { _arr: arr, _children: children, _desc: desc }, _p: PhantomData }
    }
}

impl<T: AsTv> AsTv for [T] {
    fn as_tv(&self) -> BorrowedTv<'_> {
        BorrowedTv::list(self.iter().map(|v| v.as_tv()).collect())
    }
}

// Tuples are represented as fixed-length LISTs.
macro_rules! tuple_tv {
    ($n:expr; $($t:ident $v:ident $i:tt),+) => {
        impl<$($t: IntoTv),+> IntoTv for ($($t,)+) {
            fn into_tv(self) -> Tv {
                let arr: Box<[u64]> = Box::new([$(self.$i.into_tv().0),+]);
                let p = Box::into_raw(arr) as *mut u64;
                ptr_len_tv(kind::LIST, flag::OWNED, ptr_u32(p), $n)
            }
        }

        impl<$($t: FromTv),+> FromTv for ($($t,)+) {
            fn from_tv(tv: Tv) -> Result<Self, Error> {
                let items = Vec::<Tv>::from_tv(tv)?;
                if items.len() != $n {
                    let got = items.len();
                    items.into_iter().for_each(free_tv);
                    return Err(Error::invalid_argument(format!("expected a {}-tuple, got {got} elements", $n)));
                }
                let mut it = items.into_iter();
                // check after decoding everything: so the rest are freed even if one fails.
                $(let $v = $t::from_tv(it.next().unwrap());)+
                Ok(($($v.map_err(|e| Error::invalid_argument(format!("tuple element {}: {e}", $i)))?,)+))
            }
        }

        impl<$($t: AsTv),+> AsTv for ($($t,)+) {
            fn as_tv(&self) -> BorrowedTv<'_> {
                BorrowedTv::list(vec![$(self.$i.as_tv()),+])
            }
        }
    };
}
tuple_tv!(1; A a 0);
tuple_tv!(2; A a 0, B b 1);
tuple_tv!(3; A a 0, B b 1, C c 2);
tuple_tv!(4; A a 0, B b 1, C c 2, D d 3);
tuple_tv!(5; A a 0, B b 1, C c 2, D d 3, E e 4);
tuple_tv!(6; A a 0, B b 1, C c 2, D d 3, E e 4, F f 5);
tuple_tv!(7; A a 0, B b 1, C c 2, D d 3, E e 4, F f 5, G g 6);
tuple_tv!(8; A a 0, B b 1, C c 2, D d 3, E e 4, F f 5, G g 6, H h 7);
tuple_tv!(9; A a 0, B b 1, C c 2, D d 3, E e 4, F f 5, G g 6, H h 7, I i 8);
tuple_tv!(10; A a 0, B b 1, C c 2, D d 3, E e 4, F f 5, G g 6, H h 7, I i 8, J j 9);
tuple_tv!(11; A a 0, B b 1, C c 2, D d 3, E e 4, F f 5, G g 6, H h 7, I i 8, J j 9, K k 10);
tuple_tv!(12; A a 0, B b 1, C c 2, D d 3, E e 4, F f 5, G g 6, H h 7, I i 8, J j 9, K k 10, L l 11);

impl<T: AsTv> AsTv for Vec<T> {
    fn as_tv(&self) -> BorrowedTv<'_> {
        self.as_slice().as_tv()
    }
}

impl AsTv for Error {
    /// Only category and code are passed; the message is lost (borrowed errors are rare).
    fn as_tv(&self) -> BorrowedTv<'_> {
        BorrowedTv::inline(Tv::error_inline(self.category, self.code))
    }
}

/// Export argument decoding failure → INVALID_ARGUMENT ERROR TV.
#[doc(hidden)]
pub fn arg_error(index: usize, name: &str, e: Error) -> i64 {
    let e = if e.category == category::INVALID_ARGUMENT {
        Error::invalid_argument(format!("argument {index} ({name}): {}", e.message.unwrap_or_default()))
    } else {
        e
    };
    e.into_tv().to_raw()
}

#[cfg(test)]
mod tests {
    use super::*;

    // Only paths that don't touch memory are tested natively. Memory paths are tested in conformance (wasm).

    #[test]
    fn scalar_roundtrip() {
        assert_eq!(i32::from_tv((-7i32).into_tv()).unwrap(), -7);
        assert_eq!(u32::from_tv(7u32.into_tv()).unwrap(), 7);
        assert!(bool::from_tv(true.into_tv()).unwrap());
        assert_eq!(char::from_tv('한'.into_tv()).unwrap(), '한');
        assert_eq!(f32::from_tv(1.25f32.into_tv()).unwrap(), 1.25);
        assert_eq!(i64::from_tv((-5i64).into_tv()).unwrap(), -5);
        assert_eq!(u64::from_tv(5u64.into_tv()).unwrap(), 5);
        assert_eq!(<()>::from_tv(().into_tv()), Ok(()));
    }

    #[test]
    fn numeric_coercion() {
        // I32 → u32/i64/f64
        assert_eq!(u32::from_tv(Tv::i32(5)).unwrap(), 5);
        assert!(u32::from_tv(Tv::i32(-1)).is_err());
        assert_eq!(i64::from_tv(Tv::i32(-1)).unwrap(), -1);
        assert_eq!(f64::from_tv(Tv::i32(3)).unwrap(), 3.0);
        // U32 → i32 range check
        assert!(i32::from_tv(Tv::u32(u32::MAX)).is_err());
        assert_eq!(i16::from_tv(Tv::u32(300)).unwrap(), 300);
        assert!(i8::from_tv(Tv::u32(300)).is_err());
        // f32 ← integer (only when exactly representable)
        assert_eq!(f32::from_tv(Tv::i32(16_777_216)).unwrap(), 16_777_216.0);
        assert!(f32::from_tv(Tv::i32(16_777_217)).is_err());
        // bool and char are strict
        assert!(bool::from_tv(Tv::i32(1)).is_err());
        assert!(char::from_tv(Tv::u32(65)).is_err());
        assert!(bool::from_tv(Tv::new(kind::BOOL, 0, 0, 2)).is_err());
        assert!(char::from_tv(Tv::new(kind::CHAR, 0, 0, 0xD800)).is_err());
    }

    #[test]
    fn option_and_result() {
        assert_eq!(Option::<i32>::from_tv(Tv::UNIT).unwrap(), None);
        assert_eq!(Option::<i32>::from_tv(Tv::i32(1)).unwrap(), Some(1));
        assert_eq!(Some(3i32).into_tv(), Tv::i32(3));
        let e = Result::<i32, Error>::from_tv(Tv::error_inline(category::HOST, 9)).unwrap();
        assert_eq!(e, Err(Error::code_only(category::HOST, 9)));
        assert_eq!(Result::<i32, Error>::from_tv(Tv::i32(4)).unwrap(), Ok(4));
    }

    #[test]
    fn error_tv_surfaces_as_error() {
        let e = i32::from_tv(Tv::error_inline(category::HOST, 42)).unwrap_err();
        assert_eq!(e.category, category::HOST);
        assert_eq!(e.code, 42);
        assert_eq!(Error::code_only(category::OOM, 1).into_tv(), Tv::error_inline(category::OOM, 1));
    }

    #[test]
    fn mismatch_message() {
        let e = String::from_tv(Tv::i32(1)).unwrap_err();
        assert_eq!(e.category, category::INVALID_ARGUMENT);
        assert!(e.message.unwrap().contains("expected STRING, got I32"));
    }

    #[test]
    fn empty_values_need_no_memory() {
        assert_eq!(String::from_tv(Tv::new(kind::STRING, flag::OWNED, 0, 0)).unwrap(), "");
        assert_eq!(Vec::<u8>::from_tv(Tv::new(kind::BYTES, 0, 0, 0)).unwrap(), Vec::<u8>::new());
        assert_eq!(Vec::<i32>::from_tv(Tv::new(kind::LIST, flag::OWNED, 0, 0)).unwrap(), Vec::<i32>::new());
        assert_eq!(String::new().into_tv(), Tv::new(kind::STRING, flag::OWNED, 0, 0));
    }
}
