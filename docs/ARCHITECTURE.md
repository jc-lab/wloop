# wloop Architecture

> Status: v0.1.3 (2026-12-04) — phases 1–3 (memory, sync calls, async, HTTP example) implemented for Node, Go and Kotlin
> The normative spec is [`spec/ABI.md`](../spec/ABI.md). If this document disagrees with it, the spec wins.
> Scope: a framework for Task-based async execution + pooled memory management between Guest (Rust/wasm32) ↔ Host (Node / Go / Kotlin)

---

## Contents

1. [Survey of Similar Projects](#1-survey-of-similar-projects)
2. [Review of the Proposed Design](#2-review-of-the-proposed-design)
3. [Overall Structure](#3-overall-structure)
4. [Memory Architecture](#4-memory-architecture)
5. [Tagged Value (TV) Encoding](#5-tagged-value-tv-encoding)
6. [ABI: Export / Import List](#6-abi-export--import-list)
7. [Async Model](#7-async-model)
8. [Host Loop (event-driven run-to-idle)](#8-host-loop-event-driven-run-to-idle)
9. [Ownership & Reentrancy Rules](#9-ownership--reentrancy-rules)
10. [Errors & Failure Model](#10-errors--failure-model)
11. [Per-Language Implementation](#11-per-language-implementation)
12. [Example: HTTP fetch](#12-example-http-fetch)
13. [Repository Layout & Roadmap](#13-repository-layout--roadmap)
14. [Open Questions](#14-open-questions)

---

## 1. Survey of Similar Projects

| Project | Memory management | Value-passing ABI | Guest async | Host import async | Node / Go / JVM hosts | Versus wloop requirements |
|---|---|---|---|---|---|---|
| **Component Model + WASI 0.3** | Guest-side allocator (`cabi_realloc` export) | Canonical ABI (WIT types) | ✅ native (`async func`, `future<T>`, `stream<T>`) | ✅ | Node: jco ✅ / Go: wazero has no CM support, third-party only (wacogo etc.) / JVM: not supported by Chicory·Endive (on roadmap) | Closest async model, but unusable on pure Go·JVM runtimes |
| **Extism** | **Host-side kernel allocates memory** (alloc/free via host functions) | offset(u64) + length | ❌ (stated plan to follow the standard in 2.0) | ❌ (sync host functions) | JS ✅ / Go(wazero) ✅ / Java(Chicory) ✅ | Closest on memory and multi-host, but no async |
| **Proxy-Wasm ABI** | Guest `proxy_on_memory_allocate` | pointer+length | callback style (`dispatch_http_call` → token → `on_http_call_response`) | token/callback | mainly Envoy (C++), some Go hosts | Similar async HTTP pattern but proxy-domain only, no Future/Promise model |
| **waPC** | Guest side | byte buffer | ❌ | ❌ | Go / JS / Rust | sync RPC only |
| **wasm-bindgen(-futures)** | Guest side | generates JS glue code | ✅ (JS Promise integration) | ✅ | JS only | no Go/Kotlin |
| **Asyncify / JSPI** | – | – | suspends sync code via stack switching | ✅ | JSPI is JS-engine only; Asyncify has code size and performance overhead | different approach (stack switching vs Future) |

### Conclusion

- **No existing project meets all the requirements (host-mediated pooled memory + tagged values + bidirectional Promise + Node/Go/Kotlin).**
- The closest are **Extism** (memory/multi-host) and **Component Model async / WASI 0.3** (async).
- WASI 0.3 shipped in June 2026 and standardized async, but among wloop's target hosts **Go (wazero) and JVM (Chicory/Endive)** cannot use Component Model async on pure runtimes. This is why wloop exists.
- So wloop is built as a **lightweight ABI on top of Core Wasm (MVP + multi-value)**, with semantics (Promise ↔ `future<T>`, poll loop ↔ callback-lifted export) designed to **map onto Component Model async**, keeping a future migration path open.

---

## 2. Review of the Proposed Design

| # | Item | Verdict | Summary |
|---|---|---|---|
| M1 | Memory allocation via Host functions | ⚠️ Amend | Crossing the boundary on every object allocation is slow → two-tier design: **pages (pool) from the Host, objects in the Guest** |
| M2 | Variable pool / contiguous pages | ✅ | Wasm linear memory is contiguous by nature, so "N contiguous pages (page-run)" comes for free |
| M3 | Conflict with Rust's default allocator | ⚠️ Amend | The default dlmalloc also calls `memory.grow` directly → force `#[global_allocator]` to the wloop allocator |
| T1 | 32bit flag + 32bit address | ⚠️ Amend | **No length information**. Split the 32bit control into `kind(8) | flags(8) | aux(16)` and store short lengths in aux |
| T2 | Inline numbers ≤ 32bit | ✅ | I32/U32/F32/BOOL/CHAR inline. In addition, **i64 is inline when it fits in 32 bits** (INLINE_SMALL) |
| T3 | Reusing Promise addresses | ⚠️ Amend | Reusing the same address after free causes ABA problems → **generation** counter in aux |
| T4 | i64 = BigInt in Node | ⚠️ Caution | BigInt conversion has a cost. Start with a single i64 ABI; add a split ABI (i32,i32) after benchmarking if needed |
| A1 | Guest async → returns promise | ✅ | + **eager completion**: if it finishes on the first poll, return the value directly instead of a promise |
| A2 | Host loops until complete | ⚠️ Refine | Instead of a busy loop, **completion-event-driven run-to-idle**: the guest is polled only on (new call / host completion / budget exceeded) |
| A3 | Host imports also return Promise | ✅ | PROMISE_H tag + `wloop_resolve` export for completion notification. Sync completion returns the value immediately (fast path) |
| A4 | Reentrancy | ⚠️ Needs rules | No guest export calls while an import is running (except allocation); resolves are queued and delivered when the guest is idle |
| A5 | Concurrency | ⚠️ Needs rules | An instance is single-threaded. Go/Kotlin use **one owner (actor) per instance**; parallelism comes from instance pools |
| A6 | Cancellation/timeout/panic | ⚠️ Add | Needs a cancel propagation path, and a policy for panic=abort → poison and recreate the instance |

With these amendments there are no structural problems; the architecture below incorporates them.

---

## 3. Overall Structure

```
┌──────────────────────────── Host Process (Node / Go / Kotlin) ───────────────────────────┐
│                                                                                          │
│  App code ── call("fetch_title", url) ──► wloop Host Runtime                             │
│                                           ├─ Codec (TV ⇄ native value)                   │
│                                           ├─ PageManager  (pool: page alloc/free/grow)   │
│                                           ├─ PromiseTable (host promise id → native op)  │
│                                           ├─ Loop (completion queue → resolve → poll)    │
│                                           └─ Import registry (http, timer, log, user...) │
│                                                    ▲ imports        │ exports            │
│  ┌─────────────────────────── Wasm Instance (Guest, Rust) ─────────┼───────────────────┐ │
│  │  #[wloop::export] async fn fetch_title(url) ...                 ▼                   │ │
│  │  ├─ Executor (single-thread, ready queue, Waker)                                    │ │
│  │  ├─ Allocator (size-class slab, global_allocator) ── page_alloc ──► Host PageManager │ │
│  │  ├─ PromiseCell slab (guest promise)                                                │ │
│  │  └─ HostFuture (waits on host promise)                                              │ │
│  │  Linear Memory: [data|stack|  page | page | page-run(4p) | page | ...  ]            │ │
│  └─────────────────────────────────────────────────────────────────────────────────────┘ │
└──────────────────────────────────────────────────────────────────────────────────────────┘
```

Design principles

1. **Host = OS, Guest = libc**. The Host hands out "pages" (like mmap), and the Guest carves objects out of them.
2. **Values cross the boundary as a single 64bit TV**. Small values are passed without any memory access.
3. **The Guest never blocks**. Every wait is a Promise, and the Host wakes the guest only when there is an event.
4. **The ABI is pinned down as a language-neutral spec** (`spec/ABI.md`), and all three hosts are verified by a shared conformance test suite.

---

## 4. Memory Architecture

### 4.1 Two-Tier Allocation

```
            ┌────────────────────────── Guest ──────────────────────────┐
 Vec/String │ GlobalAlloc ─► size ≤ 32KiB ─► size-class slab (16B..32KiB)│
            │             └► size > 32KiB ─► large: page-run from Host  │
            └───────────────┬──────────────────────────────┬────────────┘
                            │ wloop.page_alloc(n, align)    │ wloop.page_free(addr,n)
            ┌───────────────▼──────────── Host ─────────────▼────────────┐
            │ PageManager: free-run list (best-fit, coalescing)          │
            │              if short, memory.grow(n) → always contiguous  │
            │              quota(max_pages), stats, (opt) per-task owner │
            └────────────────────────────────────────────────────────────┘
```

- **Page unit P = 64KiB** (= wasm page, 1:1 with grow. 16KiB logical pages could also be considered via configuration)
- Host calls happen only on **slab exhaustion / large allocation / returning an empty span** → most object allocations complete inside the guest (amortized boundary cost).
- The pool size is not fixed: when there is no free run it grows via `memory.grow`. Large objects are allocated as **N contiguous pages (page-run)**, so "memory larger than the pool size" is not a problem.

### 4.2 Linear Memory Layout

```
0                __heap_base        base_page*P                                memory.size*P
├── data/rodata ──┼── shadow stack ──┼─ span(16B) ─┼─ span(64B) ─┼── large run (3P) ──┼─ free ─┤
                                      ▲ start of the region managed by PageManager (memory.size at init)
```

- PageManager records `memory.size` as `base_page` right after instantiation and never touches anything below it.
- A span is received aligned to its own size (1/2/4 pages), so the span header is found with `ptr & !(span_bytes-1)`. This is why `page_alloc` takes an alignment argument (`align_pages`).

### 4.3 Guest Allocator (`wloop::alloc`)

| Kind | Size | Method |
|---|---|---|
| small | 16B ~ 32KiB (40 size classes: 8 in steps of 16, then 4 steps per doubling) | per-class span (≤8KiB: 1 page, ≤16KiB: 2, ≤32KiB: 4) + intrusive free list. Slots are handed out by bump on first use |
| large | > 32KiB | `page_alloc(ceil(size/P), max(1, align/P))`. No header (page count is computed from the Layout size on free) |

- span header (32B, at span start): `{ magic, class, pages, in_list, cap, used, bump, free_head, next, prev }`
- If `align > 16`, use the power-of-two class ≥ `max(size, align)`, and place that class's slots at offsets that are multiples of the class size.
- Empty spans are returned to the host, keeping one per class (hysteresis).
- Internal waste is at most 12.5% per class (when the first slot of a power-of-two class is pushed back by the header).
- `GlobalAlloc::dealloc` receives the Layout (size), so no header lookup is needed to determine the class.
- Must be registered as `#[global_allocator]` (the wloop macro registers it automatically). Do not mix with Rust's default dlmalloc.

### 4.4 Host PageManager

```
state:
  base_page, max_pages
  free_runs: ordered map<start_page, npages>   // adjacent runs are merged
  stats: allocated_pages, high_water, grow_count
page_alloc(n, align):
  run = best_fit(free_runs, n, align)          // alignment leftovers go back as free runs
      ?: grow(shortfall, counting the trailing free run)  // grow failure/quota exceeded → 0 (OOM)
  return run.start * P
page_free(addr, n): must exactly match an allocation record (otherwise trap) → insert + coalesce
```

- The same algorithm is implemented in all three hosts, but it is only a few dozen lines, so the duplication is cheap.
- **Wasm memory never shrinks**: handled by a policy that recreates the instance (instance pool) once high_water crosses a threshold.
- (Phase 2, optional) `page_alloc_scoped(n, task_id)`: an arena that reclaims all of a task's pages when the task ends or is cancelled.

### 4.5 When the Host Writes to Guest Memory

Host → Guest data (arguments, HTTP responses, etc.) is written into space obtained **from the guest allocator** via the guest export `wloop_alloc(size, align)` (same approach as the Component Model's `cabi_realloc`). See [chapter 9](#9-ownership--reentrancy-rules) for reentrancy rules.

> Node caveat: after `memory.grow` the existing `ArrayBuffer` is detached. The Host runtime must not cache memory views; it checks `memory.buffer` identity and recreates them. Slices from Go (wazero) `Memory.Read` are also invalid after grow, so copy them immediately.

---

## 5. Tagged Value (TV) Encoding

### 5.1 Bit Layout

```
 63        56 55        48 47                32 31                              0
┌────────────┬────────────┬────────────────────┬─────────────────────────────────┐
│ kind (8)   │ flags (8)  │ aux (16)           │ payload (32)                    │
└────────────┴────────────┴────────────────────┴─────────────────────────────────┘
 └──────────── control (32) ───────────────────┘└── address or inline value ─────┘
```

### 5.2 kind

| kind | Name | payload | aux |
|---|---|---|---|
| 0x00 | UNIT | 0 | 0 |
| 0x01 | BOOL | 0 / 1 | – |
| 0x02 | I32 | inline (i8/i16 are widened to this too) | original bit width (optional) |
| 0x03 | U32 | inline | original bit width (optional) |
| 0x04 | F32 | inline IEEE-754 bits | – |
| 0x05 | CHAR | inline unicode scalar | – |
| 0x08 | I64 | inline (sign-extended) if INLINE_SMALL, otherwise address of an 8B box | – |
| 0x09 | U64 | same as above (zero-extended) | – |
| 0x0A | F64 | address of an 8B box | – |
| 0x10 | BYTES | data address | length (≤ 65535) |
| 0x11 | STRING | UTF-8 data address | length (≤ 65535) |
| 0x12 | STRUCT | address of encoded bytes | length |
| 0x13 | LIST | address of a TV array | element count |
| 0x20 | HANDLE | host resource id | resource type id |
| 0x30 | PROMISE_G | guest PromiseCell address | generation |
| 0x31 | PROMISE_H | host promise id | generation |
| 0x3F | ERROR | ErrorRecord address (error code if INLINE_SMALL) | category |

### 5.3 flags

| bit | Name | Meaning |
|---|---|---|
| 0 | OWNED | the receiver takes ownership → responsible for freeing after use |
| 1 | INDIRECT | payload is the address of a `Slice{ptr:u32, len:u32}` descriptor (when length > 65535) |
| 2–4 | CODEC | STRUCT encoding: 0 RAW, 1 MessagePack, 2 CBOR, 3 JSON |
| 5 | INLINE_SMALL | the I64/U64/ERROR value is stored directly in payload |
| 6–7 | reserved | 0 |

### 5.4 Design Notes

- **Short bytes/strings are (ptr, len16) with no header** → a guest `&str` can be passed borrowed without copying.
- Only long data goes through an 8B INDIRECT descriptor (the descriptor may live on the stack).
- Numbers ≤ 32bit, bool, char and small i64 need **zero memory accesses**.
- Function signatures: every export/import is `(i64 × n) -> i64` (n ≤ 8). Anything more is bundled into a STRUCT/LIST. The Host introspects export types to learn the arity.
- If memory64 is supported later, ABI v2 is planned to introduce a 2-word `(i64 ctrl, i64 addr)` form (currently out of scope).

### 5.5 Auxiliary Records

```rust
#[repr(C)] struct Slice       { ptr: u32, len: u32 }                         // 8B
#[repr(C)] struct ErrorRecord { code: u32, category: u32,
                                message: u64 /*TV STRING*/, detail: u64 /*TV*/ } // 24B
#[repr(C)] struct PromiseCell { state: u8, flags: u8, gen: u16,
                                task: u32, result: u64 /*TV*/ }                 // 16B
// state: 0 PENDING, 1 RESOLVED, 2 REJECTED, 3 CANCELLED
```

---

## 6. ABI: Export / Import List

ABI version: `wloop_abi_version() -> i32` (currently `1`). The Host refuses to instantiate on mismatch.

### 6.1 Guest exports (core)

| Function | Signature | Description |
|---|---|---|
| `wloop_abi_version` | `() -> i32` | ABI version |
| `wloop_init` | `() -> i64` | runtime initialization (allocator, executor) |
| `wloop_alloc` | `(size:i32, align:i32) -> i32` | allocate from the guest allocator (for Host → Guest data) |
| `wloop_free` | `(ptr:i32, size:i32, align:i32)` | free |
| `wloop_free_tv` | `(tv:i64)` | recursively free an OWNED TV according to its kind |
| `wloop_poll` | `(budget:i32) -> i32` | run up to budget ready tasks. Returns: `0=IDLE`, `1=YIELD` (ready tasks remain) |
| `wloop_resolve` | `(host_promise:i64, result:i64)` | notify completion of a host promise (reject if result is ERROR). Only marks the task ready; does not run it |
| `wloop_resolve_batch` | `(ptr:i32, n:i32)` | batch notification of `[ (promise TV, result TV) × n ]` |
| `wloop_cancel` | `(guest_promise:i64)` | host cancels a guest promise (task drop → cancel propagates to child host ops) |
| `wloop_promise_release` | `(guest_promise:i64)` | return the PromiseCell after the host has read the result |
| user functions | `(i64…) -> i64` | generated by `#[wloop::export]` |

### 6.2 Host imports (module `wloop`)

| Function | Signature | Description |
|---|---|---|
| `page_alloc` | `(npages:i32, align_pages:i32) -> i32` | allocate contiguous pages, 0 on failure |
| `page_free` | `(addr:i32, npages:i32)` | return pages |
| `promise_settled` | `(guest_promise:i64)` | notify that a guest promise exposed to the host has settled (called during poll; the host only records it) |
| `cancel` | `(host_promise:i64)` | guest gives up waiting on a host promise → cancel the host op |
| `timer` | `(ms:i32) -> i64` | returns PROMISE_H (for implementing sleep, timeout) |
| `now` | `() -> i64` | monotonic clock (ms) |
| `log` | `(level:i32, msg:i64)` | logging |
| `abort` | `(msg:i64)` | pass the panic message, then trap |

Extension modules use their own module names: `wloop_http`, `wloop_kv`, … and user-defined modules.

---

## 7. Async Model

### 7.1 Guest Side (Rust)

- **Executor**: single-threaded, task slab + ready queue (`VecDeque<TaskId>`), Waker = `RawWaker` holding the task id. No tokio needed (`join!`/`select!` from `futures-util` can be used).
- **Export wrapping** (`#[wloop::export] async fn`):
  1. decode argument TVs → create future → spawn task
  2. **poll once immediately (eager)** → if `Ready`, return the result TV directly (zero promise cost)
  3. if `Pending`, allocate a PromiseCell → return `PROMISE_G(ptr, gen)`
  4. on task completion, write the result to the cell → call the `wloop.promise_settled(p)` import
- **HostFuture**: if the TV returned by a host import is
  - a plain value → `Ready` immediately (sync fast path)
  - `PROMISE_H` → register `waiters[host_id] = waker` and return `Pending`; `wloop_resolve` stores the result and wakes it
  - if dropped before completion, call `wloop.cancel(host_promise)`
- **Panic**: `panic = "abort"`; the panic hook passes the message via `wloop.abort(msg)`.

### 7.2 Promise State Transitions

```
            resolve           ┌──────────┐
 PENDING ─────────────────────► RESOLVED │──┐
    │      reject             ├──────────┤  │ host reads the result
    ├─────────────────────────► REJECTED │──┼──► wloop_promise_release → cell reused (gen+1)
    │      cancel             ├──────────┤  │
    └─────────────────────────► CANCELLED│──┘
                              └──────────┘
```

### 7.3 Mapping to the Component Model

| wloop | Component Model async |
|---|---|
| PROMISE_G / PROMISE_H | `future<T>` |
| `wloop_poll` + `promise_settled` | callback-lifted export + event loop |
| `wloop_resolve` | waitable-set event delivery |
| `wloop_alloc` | `cabi_realloc` |

Keeping this mapping makes it possible to also generate CM bindings from an IDL (WIT subset) in the future.

---

## 8. Host Loop (event-driven run-to-idle)

### 8.1 Principles

The guest is polled at **exactly three points**:
1. a new export call (the eager poll happens inside the export)
2. a host op completion event arrives (→ poll after `wloop_resolve_batch`)
3. the previous poll returned `YIELD` (budget exceeded; resume after yielding for fairness)

Otherwise it **sleeps in the host's native wait mechanism** (0% CPU). No busy loop.

### 8.2 Pseudocode

```
call(fn, args):
  tv = guest[fn](encode(args))
  if not is_promise_g(tv): return decode_and_free(tv)
  fut = native_future(); waiting[tv] = fut
  ensure_loop_running()
  return fut

loop():                                       # one per instance, runs only on the owner thread
  while true:
    drain(completions) → wloop_resolve_batch  # deliver completed host ops in one batch
    st = guest.wloop_poll(BUDGET)             # import calls during poll: start new host ops, record promise_settled
    settle_recorded_promises()                # resolve native future waiting[p], release cell
    if st == YIELD: yield_to_host(); continue # Node: setImmediate / Go: select default / Kotlin: yield()
    # IDLE
    if waiting.empty and pending_host_ops.empty: stop()            # fully dormant
    if pending_host_ops.empty: reject_all(waiting, DEADLOCK); stop()
    wait_for(completions or cancel or deadline)                     # blocking wait (not a spin)
```

### 8.3 Per-Host Wait Mechanisms

| Host | Completion queue | Wait strategy | Sync API |
|---|---|---|---|
| Node | JS array + `queueMicrotask` scheduling | the event loop itself (no separate loop) | none (Promise only) |
| Go | unbounded event queue (mutex + wake channel) | one loop goroutine per instance blocks until an event arrives. On YIELD it handles queued events first, then polls again | `Call(ctx, …)`: blocks on receiving from a result channel; ctx cancellation → `wloop_cancel` (implemented) |
| Kotlin | unbounded event queue (lock + Condition) | one loop thread per instance. Spins for 50 µs before sleeping in `Condition.await` | `suspend call` / `callBlocking` / `callAsync(): CompletableFuture` for Java. Cancelling the calling coroutine → `wloop_cancel` (implemented) |

### 8.4 HTTP Call Sequence

```mermaid
sequenceDiagram
    participant App as Host App
    participant RT as wloop Host Runtime
    participant G as Guest (wasm)
    participant Net as Host HTTP Client

    App->>RT: call("fetch_title", url)
    RT->>G: fetch_title(TV STRING)
    G->>G: spawn task, eager poll
    G->>RT: wloop_http.fetch(req TV)
    RT->>Net: start async request (copy borrowed data)
    RT-->>G: PROMISE_H(id=7, gen=1)
    G-->>RT: PROMISE_G(cell, gen) (task Pending)
    Note over RT: IDLE → wait for completions (0% CPU)
    Net-->>RT: response arrives → completions.push
    RT->>G: wloop_alloc(len) / write response
    RT->>G: wloop_resolve_batch([(7, STRUCT resp)])
    RT->>G: wloop_poll(budget)
    G->>G: task resumes → extract title → cell RESOLVED
    G->>RT: wloop.promise_settled(cell)
    G-->>RT: IDLE
    RT->>RT: read cell.result → native value → wloop_promise_release
    RT-->>App: "Example Domain"
```

---

## 9. Ownership & Reentrancy Rules

### 9.1 Ownership

| Flow | Allocated by | Flag | Freed by |
|---|---|---|---|
| Host → Guest export arguments | host (`wloop_alloc`) | OWNED | guest (taken over as String/Vec as-is, no copy) |
| Guest export return value | guest | OWNED | host, via `wloop_free_tv` after reading (can be batched) |
| Guest → Host import arguments | guest | borrowed | guest. **Invalid after the import returns** → the host must copy to use it in an async op |
| Host import return value (sync) | host (`wloop_alloc`) | OWNED | guest |
| Host promise result (`wloop_resolve`) | host (`wloop_alloc`) | OWNED | guest |

### 9.2 Reentrancy

- **R1**: while an import is running, the only guest exports the host may call are `wloop_alloc`/`wloop_free`.
- **R2**: no guest export may be called inside the `page_alloc`/`page_free` imports (prevents reentrancy into the allocator).
- **R3**: `wloop_resolve*`, `wloop_cancel` and new export calls happen only while the guest is not running. If they arrive while it is running, they are queued.
- **R4**: an instance is accessed only from a single owner (thread/goroutine/coroutine dispatcher). Parallelism comes from an **instance pool**.

---

## 10. Errors & Failure Model

| category | Cause | Handling |
|---|---|---|
| GUEST | returns `Err(e)` | ERROR TV → host native exception/error |
| HOST | import failure, HTTP error, etc. | resolve with ERROR TV → guest `Result::Err` |
| CANCELLED | cancellation | guest task drop, host op cancelled |
| TIMEOUT | call deadline exceeded | same path as cancel + TIMEOUT code |
| OOM | `page_alloc` returns 0 / quota exceeded | guest alloc fails → abort; host discards the instance |
| TRAP | panic, unreachable, out-of-bounds memory access | instance **poisoned**: reject all pending promises, recreate the instance |
| DEADLOCK | IDLE with no pending host ops | reject pending promises |

- Infinite loop protection (runtime-dependent): Go/wazero can stop execution via context cancellation, Node can isolate in worker_threads and terminate; whether JVM runtimes support interruption needs to be checked during implementation.

---

## 11. Per-Language Implementation

### 11.1 Guest: Rust

- Target: `wasm32-unknown-unknown` (no WASI required). Guests that link C code may target `wasm32-wasip1`, where the Hosts fill WASI when it is turned on, or use raw imports for a custom OS layer (spec Appendix E)
- Crate layout: `wloop` (runtime, executor, TV codec), `wloop-alloc`, `wloop-macros` (`#[wloop::export]`, `#[wloop::import]`), `wloop-http` (example extension)
- Usage example:

```rust
#[wloop::export]
fn add(a: i32, b: i32) -> i32 { a + b }               // sync: returns inline I32

#[wloop::import(module = "app")]
extern "wloop" { async fn get_user(id: u32) -> Result<User, wloop::Error>; }
```

- Extending to other Guest languages: just follow the ABI spec (easy for C/Zig/AssemblyScript). Languages with their own GC heap (TinyGo etc.) need a separate review of whether the heap can sit on top of page_alloc.

### 11.2 Host Runtime Choice

| Host | Wasm runtime | Rationale |
|---|---|---|
| Node (TypeScript) | built-in `WebAssembly` (V8) | no dependencies, best performance |
| Go | **wazero** | pure Go (no cgo), easy cross-compilation |
| Kotlin/JVM | **Wasmtime (JNI)** or **Chicory** | Wasmtime for speed; Chicory (pure JVM, no JNI) where native code is not allowed. See D5 |

Host internals are wrapped behind a runtime interface (instantiation, export calls, memory read/write/grow, import registration) so the runtime can be swapped. The Kotlin host has two behind `kr.jclab.wloop.spi.WasmRuntime`.

### 11.3 Host API Shape

```ts
// Node
const wl = await Wloop.load(wasmBytes, { maxPages: 1024 });
wl.import("app", "get_user", async (id: number) => db.find(id)); // returns a Promise → PROMISE_H
const title: string = await wl.call("fetch_title", "https://example.com");
```

```go
// Go (implemented: go/host)
inst, _ := wloop.New(ctx, wasmBytes, wloop.Config{
    MaxPages: 1024,
    Imports: wloop.Imports{"app": {
        "greet":    wloop.Func(func(name string) string { return "hello, " + name }),
        "get_user": wloop.AsyncFunc(func(ctx context.Context, id uint32) (User, error) { return db.Find(ctx, id) }), // goroutine → PROMISE_H
    }},
})
title, err := wloop.CallAs[string](ctx, inst, "fetch_title", "https://example.com") // ctx cancellation → wloop_cancel
```

```kotlin
// Kotlin (implemented: kotlin)
val wl = Wloop.create(wasmBytes) {
    maxPages = 1024
    imports = imports {
        module("app") {
            function("greet") { name: String -> "hello, $name" }
            async("get_user") { id: UInt -> userRepo.find(id) }     // suspend lambda → PROMISE_H
        }
    }
}
val title: String = wl.callAs("fetch_title", "https://example.com") // suspend; coroutine cancellation → wloop_cancel
```

- Async imports in Go/Kotlin run in a separate goroutine / `Dispatchers.Default` coroutine, and completion always returns to the owner through the completion queue (R3, R4).

---

## 12. Example: HTTP fetch

Implementation: `rust/guest/wloop-http` (Guest client); Host modules kept out of the core runtimes: `js/http` (`@wloop/host-http`), `go/host/wloophttp`, `kotlin/http` (`wloop-host-http`); `examples/http-fetch/`.

The Host modules follow redirects themselves instead of leaving them to the language's HTTP client, so that every hop is checked against the allowlist and credentials are dropped when the origin changes (`Redirect::Manual` returns the 3xx instead). A failure to connect (code 5) is reported apart from a failure after the request may have been sent (code 3), so a Guest knows when a retry elsewhere is safe. The normative rules are in spec Appendix C.

### Guest

```rust
use wloop::{rt, Error};
use wloop_http::{fetch, Request};

#[wloop::export]
async fn fetch_title(url: String) -> Result<String, Error> {
    let resp = fetch(Request::get(&url).timeout_ms(10_000)).await?.error_for_status()?;  // waits on PROMISE_H
    extract_title(resp.text()?).ok_or_else(|| Error::guest(404, "no <title>"))
}

#[wloop::export]
async fn fetch_titles(urls: Vec<String>) -> Vec<Result<String, Error>> {
    rt::join_all(urls.into_iter().map(fetch_title)).await   // concurrent requests
}
```

### `wloop_http` Import Spec

Values are exchanged as tuples (fixed-length LISTs), so every host can implement it with the same TV codec alone, without a STRUCT codec. The normative definition is in `spec/ABI.md` Appendix C.

| Function | Arguments | Result |
|---|---|---|
| `fetch` | `method: STRING, url: STRING, headers: LIST<[STRING, STRING]>, body: BYTES \| UNIT, timeout_ms: U32 \| UNIT` | PROMISE_H → `[status: U32, headers: LIST<[STRING, STRING]>, body: BYTES]` |

Streaming bodies (`body_read` / HANDLE) are deferred to phase 5. For now the Host enforces a body size limit (16 MiB by default).

### Host Implementations

| Host | Implementation | Cancellation |
|---|---|---|
| Node | global `fetch()` + `AbortSignal.any([guest cancel, timeout])`, body size limit, allowlist | Guest `cancel` → `AbortController.abort()` (implemented) |
| Go | `http.NewRequestWithContext` + goroutine | context cancel (implemented) |
| Kotlin | `java.net.http.HttpClient.sendAsync` → `await()` | coroutine Job cancel → cancel the future + unsubscribe from the body (implemented) |

## 13. Repository Layout & Roadmap

```
wloop/
├── Cargo.toml                  # Rust workspace
├── spec/ABI.md                 # TV, export/import, record layouts (normative document)
├── rust/
│   ├── guest/
│   │   ├── wloop/              # TV codec, pool allocator (alloc), Host bindings, logging
│   │   ├── wloop-macros/       # #[wloop::export], #[wloop::import]
│   │   ├── wloop-http/         # async HTTP client (Host module wloop_http)
│   │   └── wloop-std/          # secure random bytes, wall clock, getrandom backend (Host module wloop_std)
│   ├── conformance/            # test guest on which every host must produce the same results
│   └── conformance-js/         # QuickJS guest: wasm32-wasip1 (Host WASI) and wasm32-unknown-unknown (raw imports)
├── js/
│   ├── host/                   # TypeScript, npm package @wloop/host
│   └── http/                   # npm package @wloop/host-http (wloop_http Host module)
├── go/host/                    # Go module (wazero); wloophttp/ = wloop_http Host module
├── kotlin/                     # Gradle
│   ├── host/                   # wloop-host (core runtime, engine-neutral)
│   ├── wasmtime/               # wloop-host-wasmtime (Wasmtime 51 through JNI; native/ = the Rust JNI library)
│   ├── chicory/                # wloop-host-chicory (Chicory 1.7, bytecode compiler)
│   └── http/                   # wloop-host-http (wloop_http Host module)
├── examples/http-fetch/        # concurrent HTTP requests inside wasm (guest + node + go + kotlin)
└── docs/
    └── ARCHITECTURE.md
```

| Phase | Scope | Status |
|---|---|---|
| 0 | Finalize `spec/ABI.md`, TV codec in 3 languages + Rust unit tests | Done (Rust·TS·Go·Kotlin) |
| 1 | Guest allocator + Host PageManager, sync export calls (Node first) | **Done** (Node·Go·Kotlin pass the same conformance guest) |
| 2 | Executor, PROMISE_G/H, host loop, timer — Node → Go → Kotlin | **Done** (Node·Go·Kotlin) |
| 3 | `wloop_http` + 3 HTTP examples, conformance suite CI | **Done** (10 HTTP tests each for Node·Go·Kotlin, verified against real URLs). CI once a remote repository exists |
| 4 | Cancellation/timeout/trap recovery, instance pool, benchmarks (decide i64 vs split ABI) | |
| 5 | IDL (WIT subset)-based binding generation, task arena, streaming body | |

---

## 14. Open Questions

| # | Question | Default proposal |
|---|---|---|
| D1 | 64KiB page unit vs 16KiB logical pages | 64KiB (1:1 with grow, simple) |
| D2 | Default STRUCT codec | MessagePack (mature libraries in all 3 languages) |
| D3 | Cost of Node i64 (BigInt) | **Decided: keep the single i64 ABI.** Phase 1 measurements show a BigInt round trip across the wasm boundary costs 12ns versus 183ns for a full `call("add")`, so most of the cost is in the JS codec → optimize the codec |
| D4 | Interface definition approach | Rust macros + hand-written host bindings at first, a WIT-subset IDL later |
| D5 | Kotlin runtime | **Decided: two engines behind one API, Wasmtime preferred.** Chicory 1.7 with its bytecode compiler was the first engine (its interpreter is about 20x slower), but a large guest function becomes a JVM method over HotSpot's 8000-byte JIT limit and stays interpreted: QuickJS ran 20 to 70 times slower than on V8. Wasmtime is reached through a small JNI library of our own, not FFM (final only in JDK 22; on 21 it needs `--enable-preview`, and preview class files only load on the exact feature release) and not an existing binding (wasmtime-java is unmaintained and years behind Wasmtime). Signals-based traps are off by default so the JVM's signal handling is untouched |
| D6 | Task arena (bulk page reclamation when a task ends) | Phase 5 optional feature |

---

### References

- WASI 0.3 release: https://wasi.dev/releases/wasi-p3 , https://bytecodealliance.org/articles/WASI-0.3
- Component Model async: https://component-model.bytecodealliance.org/design/async.html
- Extism JS SDK async issue: https://github.com/extism/js-sdk/issues/82
- Endive: https://bytecodealliance.org/articles/endive-and-the-next-chapter-of-webassembly-on-the-jvm
- Chicory: https://github.com/dylibso/chicory
- Proxy-Wasm spec: https://github.com/proxy-wasm/spec
- JSPI: https://v8.dev/blog/jspi
