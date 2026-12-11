# wloop ABI v1 (normative spec)

> Status: v1 (2026-12-04) — P1·P2 Node implementation complete
> This document is the **normative** spec that Guest and Host implementations must follow. For design background, see [`docs/ARCHITECTURE.md`](../docs/ARCHITECTURE.md).
> "MUST", "MUST NOT", "SHOULD", and "MAY" are used as defined in RFC 2119.

Phase markers: **[P1]** phase 1 (memory, synchronous calls), **[P2]** phase 2 (async). Unmarked items are P1.

---

## 1. General

| Item | Value |
|---|---|
| ABI version | `1` |
| Target | Core WebAssembly, `wasm32`, multi-value not required |
| Byte order | little-endian (wasm default) |
| Page size `P` | 65536 bytes (= wasm page) |
| Memory export name | `memory` (the Guest must export it) |
| Instance concurrency | Single-threaded. An instance is called by only one owner at a time (section 9) |

---

## 2. Tagged Value (TV)

Every export/import argument and return value is a TV represented as a single 64-bit `i64`.

```
 63        56 55        48 47                32 31                              0
┌────────────┬────────────┬────────────────────┬─────────────────────────────────┐
│ kind (8)   │ flags (8)  │ aux (16)           │ payload (32)                    │
└────────────┴────────────┴────────────────────┴─────────────────────────────────┘
```

```
tv      = (kind << 56) | (flags << 48) | (aux << 32) | payload
kind    = (tv >> 56) & 0xFF
flags   = (tv >> 48) & 0xFF
aux     = (tv >> 32) & 0xFFFF
payload =  tv        & 0xFFFF_FFFF
```

wasm `i64` is passed as a signed value, so the Host must interpret the bit pattern as an unsigned 64-bit value (MUST). (e.g. `BigInt.asUintN(64, v)` in JS)

### 2.1 kind

| Value | Name | payload | aux | Notes |
|---|---|---|---|---|
| `0x00` | UNIT | 0 | 0 | no value / `()` / `undefined` / `nil` |
| `0x01` | BOOL | 0 or 1 | 0 | any other value is a decoding error |
| `0x02` | I32 | value (two's complement) | 0 | i8 and i16 are also sent as I32 |
| `0x03` | U32 | value | 0 | u8 and u16 are also sent as U32 |
| `0x04` | F32 | IEEE-754 bits | 0 | |
| `0x05` | CHAR | Unicode scalar value | 0 | surrogates or values above 0x10FFFF are a decoding error |
| `0x08` | I64 | INLINE_SMALL: low 32 bits (sign-extended) / otherwise Box address | 0 | |
| `0x09` | U64 | INLINE_SMALL: low 32 bits (zero-extended) / otherwise Box address | 0 | |
| `0x0A` | F64 | Box address | 0 | |
| `0x10` | BYTES | data address | length | 2.3 |
| `0x11` | STRING | UTF-8 data address | length (bytes) | 2.3. Invalid UTF-8 is a decoding error |
| `0x12` | STRUCT | encoded data address | length | codec is flags.CODEC |
| `0x13` | LIST | TV array address | element count | 2.4 |
| `0x20` | HANDLE | Host resource id | resource type id | [P2] |
| `0x30` | PROMISE_G | PromiseCell address | generation | [P2] section 6 |
| `0x31` | PROMISE_H | Host promise id | generation | [P2] section 6 |
| `0x3F` | ERROR | ErrorRecord address / error code if INLINE_SMALL | category | 2.5 |

A receiver that gets an undefined kind must treat it as a decoding error (`INVALID_ARGUMENT`) (MUST).

### 2.2 flags

| bit | Name | Meaning |
|---|---|---|
| 0 (`0x01`) | OWNED | The receiver takes ownership → must free it after use (section 5) |
| 1 (`0x02`) | INDIRECT | payload is the address of a `Slice` descriptor (2.3) |
| 2–4 (`0x1C`) | CODEC | STRUCT only. `0` RAW, `1` MessagePack, `2` CBOR, `3` JSON, 4–7 reserved |
| 5 (`0x20`) | INLINE_SMALL | The I64/U64/ERROR value is stored directly in payload |
| 6–7 | reserved | Senders must send 0 (MUST), receivers must ignore them (MUST) |

### 2.3 Variable-length data (BYTES / STRING / STRUCT)

- **Short form:** if length ≤ 65535, `aux = length`, `payload = data address`.
- **Long form:** if length > 65535, set the `INDIRECT` flag, `payload = Slice address`, `aux = 0`.
  ```c
  struct Slice { uint32_t ptr; uint32_t len; };   // 8 bytes, 4-aligned
  ```
  Senders may use the long form for lengths of 65535 or less (MAY). Receivers must accept both forms (MUST).
- **Empty data:** if length is 0, `payload = 0` and `aux = 0`. Even with the OWNED flag there is no memory to free.
- **Owned buffer rule:** an OWNED data buffer must be **a block allocated with exactly `(size = length, align = 1)`** (MUST). In the long form, an OWNED Slice descriptor is also a `(8, 4)` block.
- **STRUCT in Host APIs:** at the ABI a STRUCT is a codec plus opaque bytes, and Hosts never re-encode those bytes. A Host's
  decoded value must give access to the codec and the original bytes (MUST). Turning a known codec into native values
  is up to the Host API (MAY), so it differs per language:

  | Host | Decoded STRUCT | JSON STRUCT |
  |---|---|---|
  | Node | `WloopStruct { codec, data }` | parsed into a JS value automatically (`JSON.parse`) |
  | Go | `wloop.Struct{Codec, Data}` | stays a `Struct`; `As[T]` / `CallAs[T]` / typed `Func` arguments unmarshal it |
  | Kotlin | `WStruct(codec, data)` | stays a `WStruct` (the core has no JSON dependency); decode `data` yourself |

  A library that wraps the same Guest in several languages should therefore treat STRUCT values as codec + bytes, or
  ask the Host for native values only where the table above provides them.

### 2.4 LIST

- payload is the address of an array of TVs (8 bytes each); the element count is expressed by the same rule as 2.3 (aux or the INDIRECT Slice's `len`). The Slice's `len` is the **element count**.
- The array block of an OWNED LIST is `(count × 8, 8)`, and each element carries its own OWNED status in its own flags. Freeing is recursive, starting with the elements.

### 2.5 ERROR

- **INLINE_SMALL:** `payload = code`, `aux = category`. No message.
- **Record form:** `payload = ErrorRecord address`, `aux = category`.
  ```c
  struct ErrorRecord {          // 24 bytes, 8-aligned
      uint32_t code;            // application-defined code
      uint32_t category;        // same value as aux
      uint64_t message;         // TV: STRING or UNIT
      uint64_t detail;          // TV: arbitrary (usually UNIT)
  };
  ```
  An OWNED ERROR frees the record together with the OWNED TVs inside it.
- `detail` carries structured information (for example a JSON STRUCT listing per-server failures) so that it does not
  have to be packed into the message. Hosts decode it like any other value and expose it on their error type
  (`detail` / `Detail`), and send it when a Host function throws an error that carries one. The Rust guest library keeps
  a STRUCT detail (`Error::detail`, `Error::with_json_detail`) and frees any other kind.
- An error with neither a message nor detail may use INLINE_SMALL; one with detail always uses the record form.

| category | Name | Meaning |
|---|---|---|
| 0 | GUEST | Guest application error (`Err(e)`) |
| 1 | HOST | Host function error (exception, `error` return) |
| 2 | INVALID_ARGUMENT | TV decoding failure, type mismatch, argument count mismatch |
| 3 | CANCELLED | cancelled [P2] |
| 4 | TIMEOUT | deadline exceeded [P2] |
| 5 | OOM | memory allocation failure / quota exceeded |
| 6 | TRAP | Guest trap (instance unusable) |
| 7 | DEADLOCK | promise that can never complete [P2] |
| 8 | NOT_FOUND | nonexistent export / import |

### 2.6 Box (I64 / U64 / F64)

- I64/U64 values that cannot be expressed as INLINE_SMALL, and all F64 values, are written to an `(8, 8)` block whose address goes in payload.
- Senders should use INLINE_SMALL when the value fits (SHOULD): I64 when `-2^31 ≤ v < 2^31`, U64 when `v < 2^32`.

### 2.7 Numeric conversion rules (receiving side)

Receivers must accept the value in the cases below even if the kind differs from the expected type (MUST). Everything else is `INVALID_ARGUMENT`.

| Expected type | Accepted kinds |
|---|---|
| integer (i8…i64, u8…u64) | I32, U32, I64, U64 — only when the value fits the target range |
| f32 | F32, F64 (rounded to the nearest f32), integer kinds (only when exactly representable) |
| f64 | F32, F64, integer kinds (only when |v| ≤ 2^53) |
| bool | BOOL only |
| char | CHAR only |

> This rule exists for Hosts in dynamically typed languages (JS) that cannot know the exact numeric type.

### 2.8 Option

`Option<T>` / nullable values are represented as `None → UNIT`, `Some(v) → TV of v`. Hence `Option<()>` is indistinguishable and should not be used (SHOULD NOT).

---

## 3. Memory

### 3.1 Division of responsibilities

| Layer | Owner | Unit |
|---|---|---|
| Page manager (pool) | **Host** | contiguous runs of pages `P` |
| Object allocator | **Guest** | bytes (size class slab / large run) |

- The Guest must not execute `memory.grow` directly (MUST NOT). All pages are obtained via `wloop.page_alloc`.
  Exception: C code linked into the Guest (Appendix E) may grow memory through its own libc `malloc` (`sbrk`).
- The Guest language's default allocator must also use the wloop object allocator (MUST). (Rust: `#[global_allocator]`)

### 3.2 Host page manager

- The managed region starts at `memory.size` right after instance creation (= `base_page`). Memory below it (data, stack) is left untouched.
- `page_alloc(n, a)`: returns `n` contiguous pages aligned to `a` pages (a power of two).
  1. Use the smallest free run that satisfies the request (best-fit).
  2. If none exists, grow with `memory.grow`. If a free run sits at the end of memory, include it and grow only by the shortfall.
  3. Leading/trailing leftovers created by alignment are returned as free runs.
  4. Return `0` if `maxPages` would be exceeded or grow fails.
- `page_free(addr, n)`: must be **exactly the same** `(addr, n)` as an allocated run. Otherwise (double free, partial free, out of range) the Host must trap the Guest (MUST). A freed run is merged with adjacent free runs.
- wasm memory never shrinks. Freed pages are only reused.
- The page manager owns only the pages it grew itself. It must read `memory.size` afresh before every grow and must not
  treat pages it did not hand out as free (MUST), so that memory grown by linked C code (3.1) is never handed out
  twice. `maxPages` limits only `page_alloc`; bound the whole memory with the runtime's own limit if needed.
- The Host should provide statistics (`basePages`, `committedPages`, `allocatedPages`, `freePages`, `growCount`, `highWater`) (SHOULD).

### 3.3 Guest object allocator (reference implementation: Rust `wloop::alloc`)

The only requirements visible at the ABI are the following. The internal structure is up to the implementation.

- `wloop_alloc(size, align)`: `align` is a power of two. Returns `0` on failure. If `size == 0`, it may return `align` (dangling, no free needed).
- `wloop_free(ptr, size, align)`: must be passed the same `(size, align)` as at allocation (MUST). Does nothing if `ptr == 0` or `size == 0`.

Reference implementation overview:

| Kind | Condition | Strategy |
|---|---|---|
| small | class size ≤ 32768 | 40 size classes (16·32·…·128, then 4 steps per doubling). Slots are laid out in per-class spans (1/2/4 pages, aligned to span size). The 32B span header sits at the start of the span |
| large | otherwise | `page_alloc(ceil(size / P), max(1, align / P))`, no header |

- Small allocations with `align > 16` use a power-of-two class of at least `max(size, align)`, and slots in power-of-two classes are placed at offsets that are multiples of the class size.
- One empty span is cached per class; any more are returned with `page_free`.

---

## 4. Guest exports

| Name | Signature | Phase | Description |
|---|---|---|---|
| `memory` | memory | P1 | linear memory |
| `_initialize` | `()` | P1 | optional. Reactor initialization: runs static constructors (e.g. wasi-libc's). If exported, the Host calls it exactly once, right after instantiation and before `wloop_abi_version` (MUST). The Rust `wloop` crate defines it (Appendix E) |
| `wloop_abi_version` | `() -> i32` | P1 | returns `1` |
| `wloop_init` | `() -> i64` | P1 | runtime initialization. UNIT or ERROR TV. The Host must call it exactly once, before any other export (MUST) |
| `wloop_alloc` | `(size: i32, align: i32) -> i32` | P1 | 3.3 |
| `wloop_free` | `(ptr: i32, size: i32, align: i32)` | P1 | 3.3 |
| `wloop_free_tv` | `(tv: i64)` | P1 | recursively frees an OWNED TV according to its kind. Does nothing if not OWNED |
| `wloop_poll` | `(budget: i32) -> i32` | P2 | runs at most `budget` ready tasks. `0` = IDLE, `1` = YIELD |
| `wloop_resolve` | `(promise: i64, result: i64)` | P2 | notifies completion of a Host promise (6.3) |
| `wloop_resolve_batch` | `(ptr: i32, n: i32)` | P2 | batch notification of `[ {promise: u64, result: u64} × n ]` (16B elements, 8-aligned). The Host creates the array with `wloop_alloc` and the Guest frees it |
| `wloop_cancel` | `(promise: i64)` | P2 | cancels a Guest promise. If in progress, drops the task (propagating `cancel` to child Host operations); if already settled, frees the result. Either way the cell is released too, so `wloop_promise_release` is not called |
| `wloop_promise_release` | `(promise: i64)` | P2 | releases a Guest promise whose result the Host has taken |
| user functions | `(i64 × n) -> i64`, `0 ≤ n ≤ 16` | P1 | names must not start with `wloop_` (MUST NOT) |

- A Guest that exports `_start` (a WASI command module) is rejected with `INVALID_ARGUMENT` (MUST).
- The Host determines arity from the export's wasm signature. If the argument count differs, the Host must fail with `INVALID_ARGUMENT` before calling (MUST).
- OWNED arguments received by a user function are freed by the Guest. If the returned TV is OWNED, the Host must free it with `wloop_free_tv` after reading it (MUST).

---

## 5. Ownership

| Flow | Memory allocated by | flags | Freed by |
|---|---|---|---|
| Host → Guest export arguments | Host via `wloop_alloc` | OWNED | Guest |
| Guest export return value | Guest | OWNED | Host via `wloop_free_tv` |
| Guest → Host import arguments | Guest | borrowed (no OWNED) | Guest. **Invalid once the import returns** |
| Host import return value | Host via `wloop_alloc` | OWNED | Guest |
| Host promise result (`wloop_resolve`) [P2] | Host via `wloop_alloc` | OWNED | Guest |

- To use the data of a borrowed TV after the import returns, the Host must copy it (MUST).
- The Host must not free a TV that is not OWNED (MUST NOT).

---

## 6. Async [P2]

### 6.1 PromiseCell

```c
struct PromiseCell {            // 16 bytes, 8-aligned
    uint8_t  state;             // 0 PENDING, 1 RESOLVED, 2 REJECTED, 3 CANCELLED
    uint8_t  flags;             // reserved
    uint16_t gen;               // valid only if equal to the TV's aux
    uint32_t task;              // Guest-internal task id
    uint64_t result;            // result TV after settle (ERROR TV if REJECTED)
};
```

### 6.2 Guest async export

1. The export creates a future and **polls it once immediately**. If it completes, the result TV is returned as is.
2. If it is pending, a PromiseCell is allocated and `PROMISE_G(cell, gen)` is returned.
3. On completion, the result is written to the cell and `wloop.promise_settled(promise)` is called.
4. The Host must read the result TV (ownership transfer) and call `wloop_promise_release(promise)` (MUST).
5. If the Host no longer wants the result (e.g. the caller cancelled), it calls `wloop_cancel(promise)`. Even after receiving the settle notification, if it has not taken the result, it cleans up with `wloop_cancel`.
6. The Guest must ignore `wloop_cancel`/`wloop_promise_release` if the `PROMISE_G` generation (aux) differs from the cell or the cell has already been released (MUST).

### 6.3 Host async import

1. An import either returns the result immediately (synchronous completion) or returns `PROMISE_H(id, gen)`.
2. When the operation completes, the Host, **while the Guest is not running**, makes the result an OWNED TV and calls `wloop_resolve(promise, result)`. `wloop_resolve` only marks the task ready; it does not run it.
3. If the Guest gives up waiting, it calls `wloop.cancel(promise)`. After that, the Host must not resolve that promise (MUST NOT).

### 6.4 Host loop

The Host calls `wloop_poll` only in these cases: (1) after an export call (even if the result is not PROMISE_G: the export may have spawned a background task), (2) after `wloop_resolve`/`wloop_cancel`, (3) after a previous `wloop_poll` returned YIELD. Otherwise it must sleep using the Host language's waiting mechanism (MUST, no busy loop). After YIELD, it is recommended to yield once to the Host event loop and then poll again (SHOULD).

`promise_settled` calls made by the Guest during `wloop_poll` are only recorded; the results are taken after `wloop_poll` returns (R3).

If the loop is IDLE, no Host operation is in progress, and an incomplete PROMISE_G exists, that call can never finish, so it is recommended to reject it with `DEADLOCK` (SHOULD). For designs where one export is woken only by another export call, the Host should allow this detection to be turned off (SHOULD).

### 6.5 Cancelling Host functions

When starting a PROMISE_H operation, the Host should also create a cancellation mechanism (Node: `AbortSignal`, Go: `context.Context`, Kotlin: `Job`) and abort the operation on the Guest's `wloop.cancel` or on instance poison (SHOULD).

---

## 7. Host imports (module `wloop`)

| Name | Signature | Phase | Description |
|---|---|---|---|
| `page_alloc` | `(npages: i32, align_pages: i32) -> i32` | P1 | 3.2. `0` on failure |
| `page_free` | `(addr: i32, npages: i32)` | P1 | 3.2 |
| `log` | `(level: i32, msg: i64)` | P1 | level: 0 trace, 1 debug, 2 info, 3 warn, 4 error. msg is a borrowed STRING |
| `abort` | `(msg: i64)` | P1 | records a panic message. The Guest traps after it returns |
| `promise_settled` | `(promise: i64)` | P2 | 6.2 |
| `cancel` | `(promise: i64)` | P2 | 6.3 |
| `timer` | `(ms: i32) -> i64` | P2 | PROMISE_H that resolves to UNIT after `ms` |
| `now` | `() -> i64` | P2 | monotonic clock (ms), a raw `i64`, not an I64 TV |

User imports use a different module name. Their signature is `(i64 × n) -> i64`, and if the Host function fails it returns an ERROR TV with category `HOST`.
Two kinds of imports are not TV functions: `wasi_snapshot_preview1`, and raw imports supplied by the Host application
(Appendix E).

---

## 8. Reentrancy rules

- **R1.** While an import is running, the only Guest exports the Host may call are `wloop_alloc`, `wloop_free`, and `wloop_free_tv`.
- **R2.** While `page_alloc` or `page_free` is running, no Guest export may be called (MUST NOT).
- **R3.** [P2] `wloop_resolve`, `wloop_cancel`, and user export calls are made only while the Guest is not running. Those that arrive while it is running are queued.

## 9. Concurrency

An instance must be called from a single owner only (thread / goroutine / single-threaded dispatcher) (MUST). Parallelism is obtained by using multiple instances.

## 10. Failure handling

- After a Guest trap (including panic), the instance is **poisoned**. The Host must fail all subsequent calls with a `TRAP` error (MUST).
- If `page_alloc` returns `0`, the Guest allocation fails, and the Rust reference implementation traps via `handle_alloc_error`.

---

## Appendix A. Constants

```
KIND  UNIT=0x00 BOOL=0x01 I32=0x02 U32=0x03 F32=0x04 CHAR=0x05
      I64=0x08 U64=0x09 F64=0x0A
      BYTES=0x10 STRING=0x11 STRUCT=0x12 LIST=0x13
      HANDLE=0x20 PROMISE_G=0x30 PROMISE_H=0x31 ERROR=0x3F
FLAG  OWNED=0x01 INDIRECT=0x02 CODEC_MASK=0x1C (shift 2) INLINE_SMALL=0x20
CAT   GUEST=0 HOST=1 INVALID_ARGUMENT=2 CANCELLED=3 TIMEOUT=4 OOM=5 TRAP=6 DEADLOCK=7 NOT_FOUND=8
PAGE  65536
SHORT_MAX_LEN 65535
```

## Appendix B. Encoding examples

| Value | TV (hex) |
|---|---|
| `()` | `0000_0000_0000_0000` |
| `true` | `0100_0000_0000_0001` |
| `-1i32` | `0200_0000_FFFF_FFFF` |
| `1.5f32` | `0400_0000_3FC0_0000` |
| `-5i64` (inline) | `0820_0000_FFFF_FFFB` |
| `"hi"` @0x110000, owned | `1101_0002_0011_0000` |
| 70000-byte BYTES, Slice @0x2000, owned | `1003_0000_0000_2000` |
| ERROR GUEST code 7 (inline) | `3F20_0000_0000_0007` |

## Appendix C. Extension module `wloop_http`

The Host module used by the Guest library `wloop-http`. All Hosts should implement it with the same semantics (SHOULD).

| import | Arguments | Result |
|---|---|---|
| `wloop_http.fetch` | `method: STRING`, `url: STRING`, `headers: LIST<LIST[STRING, STRING]>`, `body: BYTES or UNIT`, `timeout_ms: U32 or UNIT`, `redirect: STRING or UNIT` | PROMISE_H → `LIST[status: U32, headers: LIST<LIST[STRING, STRING]>, body: BYTES]` |

- If `timeout_ms` is UNIT, the Host default is used. The timeout covers the whole exchange, including redirects.
- `redirect` is `"follow"` (UNIT means the same) or `"manual"`. Any other value is an INVALID_ARGUMENT error.
- Failures resolve to an ERROR TV.

**Redirects.** With `"manual"`, a 3xx response is returned as is (with its `location` header). With `"follow"`, the Host
follows redirects itself rather than leaving them to its HTTP client, so that every hop gets the same checks:

1. Only 301, 302, 303, 307 and 308 responses that carry a `Location` header are followed; any other response is returned.
   At most 20 redirects are followed; one more is error code 6.
2. `Location` is resolved against the current URL. The result is checked exactly like the original URL: a URL that is not
   http/https is error code 1, and a host rejected by the Host policy is error code 2.
3. A 303 (unless the method is HEAD), or a 301/302 for a POST, continues as GET without a body, and the request headers
   `content-type`, `content-length`, `content-encoding`, `content-language` and `content-location` are dropped.
   307/308 keep the method and body.
4. When the redirect changes origin (scheme, host or port), the request headers `authorization`, `proxy-authorization`
   and `cookie` are dropped.

| Situation | category | code |
|---|---|---|
| invalid URL, scheme other than http/https (also for a redirect target) | HOST | 1 |
| rejected by Host policy (allowlist; also for a redirect target) | HOST | 2 |
| failure after a connection was established: the request may have been sent | HOST | 3 |
| response body exceeds Host limit | HOST | 4 |
| no connection could be established (DNS, connection refused or timed out, TLS handshake): the request was **not** sent | HOST | 5 |
| more than 20 redirects | HOST | 6 |
| timeout | TIMEOUT | 0 |
| cancelled by Guest | CANCELLED | 0 |

- 4xx/5xx HTTP status codes are not errors (they are returned as a response).
- Code 5 is a guarantee that the request did not reach the server, so the Guest may retry it elsewhere even when it is not
  idempotent. A Host reports code 5 only for failures it can positively attribute to connection setup and reports
  anything ambiguous (for example a reset on a reused connection) as code 3. A timeout is always TIMEOUT, whichever phase
  it hit.

## Appendix D. Extension module `wloop_std` (optional)

Secure random bytes and wall-clock time, which a `wasm32-unknown-unknown` Guest cannot get on its own (`now` in chapter 7
is a monotonic clock). Used by the Guest library `wloop-std`. A Host provides it only when asked to (Node and Kotlin:
`stdImports()`; Go: `wloop.StdImports()`); a Guest that imports it cannot be instantiated without it. Both imports are
synchronous.

| import | Arguments | Result |
|---|---|---|
| `wloop_std.random_bytes` | `len: U32` | `BYTES` of exactly `len` bytes from a cryptographically secure generator |
| `wloop_std.unix_time_ms` | none | `I64`: milliseconds since the Unix epoch (wall clock; it may jump) |

- A Host must serve `len` up to 1 MiB (1048576) (MUST) and may answer larger requests with INVALID_ARGUMENT (MAY).
  `wloop-std` requests at most 64 KiB per call.
- `wloop-std` also provides getrandom's custom backend (`register_getrandom!`), so that `getrandom` 0.3/0.4 (and the
  crates built on it) draw from `random_bytes`.

---

## Appendix E. Guests with C code: WASI and raw imports

A Guest may link C code (e.g. QuickJS through `rquickjs`). Such code needs an OS layer, which a Host application can
supply in two ways, both opt-in: the Host's built-in WASI (E.2) or raw imports (E.3). A Guest that imports neither is
unaffected.

### E.1 Reactor initialization

C code may have static constructors, run by wasm-ld's `__wasm_call_ctors`. A module that has constructors but no
`_initialize` export is treated by wasm-ld as a command: every export is wrapped so that the constructors run again on
each call. A Guest therefore exports `_initialize` (call `__wasm_call_ctors` once; trap if called twice), and the Host
calls it before `wloop_abi_version` (chapter 4). From rustc 1.100, a WASI `cdylib` gets it from wasi-libc's
`crt1-reactor.o`; for wasm32-unknown-unknown, and for WASI with older rustc, the Rust `wloop` crate defines it.

### E.2 `wasm32-wasip1`: Host-provided WASI

A Guest built for `wasm32-wasip1` links wasi-libc and imports `wasi_snapshot_preview1`. The Host fills that module
only when the Host application turns WASI on (Go: `Config.WASI`; Node: `wasi`; Kotlin: `WloopConfig.wasi`). Otherwise
the Guest fails to load with `NOT_FOUND` ("WASI is off"), unless the module is supplied as raw imports (E.3). Setting
both is `INVALID_ARGUMENT`.

The settings are the arguments, the environment, the stdin bytes and the stdout/stderr destinations, plus a
Host-specific hook for the rest (Go: `Configure` on the wazero `ModuleConfig`; Kotlin: `WasiConfig.directories`, and on
Chicory `wasiOptions` for its `WasiOptions.Builder`; Node: `overrides`, which replaces or adds individual functions).
With no settings, an instance gets:

| Function(s) | Behavior |
|---|---|
| `args_*`, `environ_*` | the configured arguments and environment; empty by default. NUL in either, or `=` in a variable name, is `INVALID_ARGUMENT` |
| `clock_time_get`, `clock_res_get` | realtime: wall clock; monotonic (and the CPU-time clocks): a monotonic clock |
| `random_get` | a cryptographically secure generator |
| `fd_write` on fd 1 / 2 | the configured destination, or by default each `\n`-terminated line goes to the Host log at `info` (stdout) / `warn` (stderr). A partial line waits for its newline (at most 64 KiB) and is flushed when the instance closes |
| `fd_read` on fd 0 | the configured stdin bytes, read from the start by each instance; end of file by default |
| other fds, `fd_prestat_get`, `path_*` | `EBADF` (no files; no preopens). Go and Kotlin on Chicory can mount directories through the hook |
| `proc_exit(code)` | ends the call as `TRAP` ("guest called proc_exit(code)") and poisons the instance |
| `poll_oneoff`, `sched_yield` | clock subscriptions sleep; stdio is always ready |

- The functions operate on the Guest's exported `memory`, the same memory the TV ABI uses. wasi-libc's `malloc` and
  the wloop allocator share it (3.1, 3.2).
- Implementations: Go uses wazero's `wasi_snapshot_preview1`, Kotlin uses Chicory's `WasiPreview1` on Chicory and a
  Kotlin implementation of the subset above on Wasmtime (other functions return `EBADF`, sockets `ENOSYS`), and Node
  uses a small JS implementation of the subset above (other functions return `ENOSYS` unless `overrides` supplies
  them), which also runs in browsers.

### E.3 Raw imports

A Host application may supply imports that bypass the TV ABI, with whatever wasm signature the Guest declares (Go:
`Config.RawImports`; Node: `rawImports`; Kotlin: `WloopConfig.rawImports`). For example, `rquickjs` built for
`wasm32-unknown-unknown` replaces the libc OS layer with its own shim, whose only import is
`env.__rquickjs_host_now_us() -> f64` (microseconds since the Unix epoch).

- A module named in the raw imports is supplied entirely by them, in place of user TV imports of the same name.
  Supplying `wasi_snapshot_preview1` this way implements WASI entirely yourself; it cannot be combined with the
  built-in WASI (E.2). A missing function is reported like any missing
  import, with the suffix `(rawImports)`.
- The runtime module `wloop` cannot be supplied this way (`INVALID_ARGUMENT`).
- Signatures are checked when the Guest is instantiated (by the wasm runtime, or by the Kotlin Host against the
  declared `WasmFuncType`).
