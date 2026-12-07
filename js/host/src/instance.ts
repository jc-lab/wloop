// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop instance: loading, import wiring, export calls, async loop (spec/ABI.md chapter 4, chapters 6–10).

import { decode, encode, encodeHostError, errorInline, type GuestMemory } from "./codec.ts";
import { WloopError } from "./errors.ts";
import { PageError, PageManager, type PageStats } from "./page-manager.ts";
import { ABI_VERSION, Category, Kind, PAGE, fromRaw, isOwned, makeTv, splitTv } from "./tv.ts";
import { WASI_MODULE, WasiExit, validateWasiOptions, wasiImports, type WasiOptions } from "./wasi.ts";

/** Host function call info. Passed as the last argument to user Host functions. */
export interface HostCallContext {
  readonly module: string;
  readonly name: string;
  /** Aborted when the Guest no longer waits for the result (cancellation/timeout). Created on first access. */
  readonly signal: AbortSignal;
}

/**
 * Host function. Arguments are decoded JS values, followed by a {@link HostCallContext}.
 * Returning a value completes synchronously; returning a Promise makes it async (PROMISE_H). Throwing produces a HOST error.
 */
export type HostFunction = (...args: any[]) => unknown;

export type LogLevel = 0 | 1 | 2 | 3 | 4;
export const LOG_LEVELS = ["trace", "debug", "info", "warn", "error"] as const;

export interface WloopOptions {
  /** Maximum number of pages an instance may use (default 16384 = 1 GiB). */
  maxPages?: number;
  /** User imports: `{ module: { function: implementation } }`. */
  imports?: Record<string, Record<string, HostFunction>>;
  /** Guest log handler. Defaults to console. */
  log?: (level: LogLevel, message: string) => void;
  /** Maximum number of tasks to run per `wloop_poll` (default 64). */
  pollBudget?: number;
  /**
   * Whether to fail calls that can never finish with DEADLOCK (default true, spec 6.4).
   * Turn off if an export is designed to be woken only by another export call.
   */
  detectDeadlock?: boolean;
  /**
   * Imports handed to WebAssembly as they are, outside the TV ABI: `{ module: { name: function | global | ... } }`,
   * or a function that builds them from a {@link RawImportEnv} (for functions that read or write guest memory).
   * Use them for imports a guest's C code declares itself, e.g. rquickjs' `env.__rquickjs_host_now_us() -> f64`
   * on wasm32-unknown-unknown.
   *
   * A module named here is supplied entirely by `rawImports` and replaces any module of the same name in `imports`;
   * supplying `wasi_snapshot_preview1` here implements WASI yourself (leave `wasi` unset then). The runtime module
   * `wloop` cannot be replaced.
   */
  rawImports?: WebAssembly.Imports | ((env: RawImportEnv) => WebAssembly.Imports);
  /**
   * Turns on the built-in WASI preview 1 for guests that import `wasi_snapshot_preview1` (wasm32-wasip1); `{}` gives
   * the defaults. Unset, WASI is off and such a guest fails with NOT_FOUND.
   */
  wasi?: WasiOptions;
}

/** Passed to a `rawImports` builder. */
export interface RawImportEnv {
  /** The guest's exported memory. Available once instantiation has created it (not while imports are being built). */
  readonly memory: WebAssembly.Memory;
}

export interface InvokeOptions {
  /** When aborted, cancels the Guest task and ends with a CANCELLED error. */
  signal?: AbortSignal;
}

type CoreExports = {
  memory: WebAssembly.Memory;
  wloop_abi_version: () => number;
  wloop_init: () => bigint;
  wloop_alloc: (size: number, align: number) => number;
  wloop_free: (ptr: number, size: number, align: number) => void;
  wloop_free_tv: (tv: bigint) => void;
  wloop_poll: (budget: number) => number;
  wloop_resolve: (promise: bigint, result: bigint) => void;
  wloop_resolve_batch: (ptr: number, n: number) => void;
  wloop_cancel: (promise: bigint) => void;
  wloop_promise_release: (promise: bigint) => void;
};

const CORE_EXPORTS = [
  "wloop_abi_version",
  "wloop_init",
  "wloop_alloc",
  "wloop_free",
  "wloop_free_tv",
  "wloop_poll",
  "wloop_resolve",
  "wloop_resolve_batch",
  "wloop_cancel",
  "wloop_promise_release",
] as const;

/** PromiseCell.state (spec 6.1). */
const CELL_RESOLVED = 1;
const CELL_REJECTED = 2;

interface Deferred {
  resolve(v: unknown): void;
  reject(e: unknown): void;
  cleanup?: () => void;
}

/** An in-flight Host async operation (PROMISE_H). */
interface HostOp {
  cancel(): void;
}

interface Completion {
  promise: bigint;
  value: unknown;
  failed: boolean;
}

function defaultLog(level: LogLevel, message: string): void {
  const line = `[wloop:${LOG_LEVELS[level] ?? level}] ${message}`;
  if (level >= 3) console.error(line);
  else console.log(line);
}

const isThenable = (v: unknown): v is PromiseLike<unknown> =>
  v !== null && (typeof v === "object" || typeof v === "function") && typeof (v as PromiseLike<unknown>).then === "function";

/** A single wloop guest module instance. Use from a single thread only (spec chapter 9). */
export class Wloop {
  readonly module: WebAssembly.Module;
  #instance!: WebAssembly.Instance;
  #core!: CoreExports;
  #memory!: WebAssembly.Memory;
  #pages!: PageManager;
  readonly #userExports = new Map<string, (...args: bigint[]) => bigint>();
  readonly #options: WloopOptions;
  readonly #mem: GuestMemory;
  #bytes = new Uint8Array(0);
  #view = new DataView(new ArrayBuffer(0));
  /** Whether Guest code is running (reentrancy detection). */
  #inGuest = false;
  #poisoned: WloopError | undefined;
  #abortMessage: string | undefined;

  // ---- async state ----
  /** Guest promises whose results the Host is waiting for (key: PROMISE_G TV). */
  readonly #guestPending = new Map<bigint, Deferred>();
  /** Host operations the Guest is waiting on (key: PROMISE_H TV). */
  readonly #hostOps = new Map<bigint, HostOp>();
  /** Host operations that finished but are not yet delivered to the Guest. */
  #completions: Completion[] = [];
  /** Guest promises reported via `promise_settled` during poll. */
  #settled: bigint[] = [];
  /** Guest promises to `wloop_cancel` on the next pump. */
  #cancels: bigint[] = [];
  #nextHostId = 1;
  #pumpScheduled = false;

  private constructor(module: WebAssembly.Module, options: WloopOptions) {
    this.module = module;
    this.#options = options;
    this.#mem = {
      bytes: () => this.#refresh().bytes,
      view: () => this.#refresh().view,
      alloc: (size, align) => this.#alloc(size, align),
      free: (ptr, size, align) => this.#guestCall(() => this.#core.wloop_free(ptr, size, align)),
      freeTv: (tv) => this.#guestCall(() => this.#core.wloop_free_tv(tv)),
    };
  }

  /** Compiles and instantiates asynchronously. */
  static async instantiate(source: BufferSource | WebAssembly.Module, options: WloopOptions = {}): Promise<Wloop> {
    const module = source instanceof WebAssembly.Module ? source : await WebAssembly.compile(source);
    const w = new Wloop(module, options);
    const instance = await WebAssembly.instantiate(module, w.#buildImports());
    w.#attach(instance);
    return w;
  }

  /** Compiles and instantiates synchronously (for small modules). */
  static instantiateSync(source: BufferSource | WebAssembly.Module, options: WloopOptions = {}): Wloop {
    const module = source instanceof WebAssembly.Module ? source : new WebAssembly.Module(source);
    const w = new Wloop(module, options);
    w.#attach(new WebAssembly.Instance(module, w.#buildImports()));
    return w;
  }

  /** List of user export names. */
  get exportNames(): string[] {
    return [...this.#userExports.keys()];
  }

  has(name: string): boolean {
    return this.#userExports.has(name);
  }

  /** Argument count. */
  arity(name: string): number | undefined {
    return this.#userExports.get(name)?.length;
  }

  /** Whether the instance is unusable after a trap. */
  get poisoned(): boolean {
    return this.#poisoned !== undefined;
  }

  get memory(): WebAssembly.Memory {
    return this.#memory;
  }

  get pages(): PageManager {
    return this.#pages;
  }

  /** Raw instance (for advanced use and debugging). */
  get instance(): WebAssembly.Instance {
    return this.#instance;
  }

  stats(): PageStats {
    return this.#pages.stats();
  }

  /** Number of in-flight async operations. */
  get pending(): { guestPromises: number; hostOps: number } {
    return { guestPromises: this.#guestPending.size, hostOps: this.#hostOps.size };
  }

  /**
   * Calls an export synchronously. Arguments are JS values (typed with `T.u32(…)` etc. when needed).
   * Throws WloopError if the Guest returns ERROR.
   * Async exports can be called too if they finish on the first poll, but INVALID_ARGUMENT is thrown if they need to wait → use `callAsync`.
   */
  call(name: string, ...args: unknown[]): unknown {
    const tv = this.#callRaw(name, args);
    this.#schedulePump(); // a background task may have been created
    if (splitTv(tv).kind === Kind.PROMISE_G) {
      this.#guestCall(() => this.#core.wloop_cancel(tv));
      throw WloopError.invalidArgument(`export "${name}" did not complete synchronously; use callAsync()`);
    }
    return this.#takeResult(tv);
  }

  /** Calls an export and returns the result as a Promise. Works for sync exports too. */
  callAsync(name: string, ...args: unknown[]): Promise<unknown> {
    return this.invoke(name, args);
  }

  /** Options variant of {@link callAsync}. */
  invoke(name: string, args: unknown[], options: InvokeOptions = {}): Promise<unknown> {
    return new Promise((resolve, reject) => {
      const { signal } = options;
      if (signal?.aborted) {
        reject(cancelledError(signal));
        return;
      }
      let tv: bigint;
      try {
        tv = this.#callRaw(name, args);
      } catch (e) {
        reject(e);
        return;
      }
      this.#schedulePump();
      if (splitTv(tv).kind !== Kind.PROMISE_G) {
        try {
          resolve(this.#takeResult(tv));
        } catch (e) {
          reject(e);
        }
        return;
      }
      const d: Deferred = { resolve, reject };
      if (signal) {
        const onAbort = () => {
          if (this.#guestPending.delete(tv)) {
            this.#cancels.push(tv);
            this.#schedulePump();
            reject(cancelledError(signal));
          }
        };
        signal.addEventListener("abort", onAbort, { once: true });
        d.cleanup = () => signal.removeEventListener("abort", onAbort);
      }
      this.#guestPending.set(tv, d);
    });
  }

  // -------------------------------------------------------------------------
  // Calls
  // -------------------------------------------------------------------------

  #callRaw(name: string, args: unknown[]): bigint {
    this.#checkUsable();
    if (this.#inGuest) {
      throw WloopError.invalidArgument(`re-entrant call to "${name}" while the guest is running (spec R1)`);
    }
    const fn = this.#userExports.get(name);
    if (!fn) throw WloopError.notFound(`export "${name}" not found`);
    if (args.length !== fn.length) {
      throw WloopError.invalidArgument(`export "${name}" takes ${fn.length} argument(s), got ${args.length}`);
    }
    const encoded: bigint[] = [];
    try {
      for (const a of args) encoded.push(encode(this.#mem, a));
    } catch (e) {
      for (const t of encoded) this.#mem.freeTv(t);
      throw e;
    }
    return fromRaw(this.#guestCall(() => fn(...encoded)));
  }

  /** Decodes and frees an OWNED TV. Throws if it is an ERROR. */
  #takeResult(tv: bigint): unknown {
    let value: unknown;
    try {
      value = decode(this.#mem, tv);
    } finally {
      if (isOwned(tv)) this.#mem.freeTv(tv);
    }
    if (value instanceof WloopError) throw value;
    return value;
  }

  // -------------------------------------------------------------------------
  // Async loop (spec 6.4): polls the Guest only when there are completion events.
  // -------------------------------------------------------------------------

  #schedulePump(macro = false): void {
    if (this.#pumpScheduled || this.#poisoned) return;
    this.#pumpScheduled = true;
    const run = () => {
      this.#pumpScheduled = false;
      this.#pump();
    };
    // After YIELD, yield to a macrotask so I/O can run.
    if (macro) setImmediate(run);
    else queueMicrotask(run);
  }

  #pump(): void {
    if (this.#poisoned) return;
    try {
      for (const p of this.#cancels.splice(0)) this.#guestCall(() => this.#core.wloop_cancel(p));
      this.#deliverCompletions();
      const status = this.#guestCall(() => this.#core.wloop_poll(this.#options.pollBudget ?? 64));
      this.#drainSettled();
      if (status === 1) {
        this.#schedulePump(true);
        return;
      }
      if (this.#completions.length || this.#cancels.length) {
        this.#schedulePump();
        return;
      }
      this.#checkDeadlock();
    } catch {
      // #guestCall has already poisoned the instance and failed all pending calls.
    }
  }

  #deliverCompletions(): void {
    const batch = this.#completions.splice(0);
    if (batch.length === 0) return;
    const pairs: Array<[bigint, bigint]> = batch.map((c) => [
      c.promise,
      c.failed ? encodeHostError(this.#mem, c.value) : this.#encodeOrError(c.value),
    ]);
    if (pairs.length === 1) {
      const [p, r] = pairs[0];
      this.#guestCall(() => this.#core.wloop_resolve(p, r));
      return;
    }
    let arr: number;
    try {
      arr = this.#alloc(pairs.length * 16, 8);
    } catch {
      for (const [p, r] of pairs) this.#guestCall(() => this.#core.wloop_resolve(p, r));
      return;
    }
    const dv = this.#mem.view();
    pairs.forEach(([p, r], i) => {
      dv.setBigUint64(arr + i * 16, p, true);
      dv.setBigUint64(arr + i * 16 + 8, r, true);
    });
    this.#guestCall(() => this.#core.wloop_resolve_batch(arr, pairs.length));
  }

  #encodeOrError(v: unknown): bigint {
    try {
      return encode(this.#mem, v);
    } catch (e) {
      return encodeHostError(this.#mem, e);
    }
  }

  /** Fetches the results of Guest promises settled during poll and settles the JS Promises. */
  #drainSettled(): void {
    for (const p of this.#settled.splice(0)) {
      const d = this.#guestPending.get(p);
      if (!d) {
        // The waiter already cancelled: discard the result and return the cell.
        this.#guestCall(() => this.#core.wloop_cancel(p));
        continue;
      }
      this.#guestPending.delete(p);
      d.cleanup?.();
      const cell = splitTv(p).payload;
      const dv = this.#mem.view();
      const state = dv.getUint8(cell);
      const result = dv.getBigUint64(cell + 8, true);
      try {
        if (state !== CELL_RESOLVED && state !== CELL_REJECTED) {
          throw WloopError.trap(`promise settled with unexpected state ${state}`);
        }
        let value: unknown;
        try {
          value = this.#takeResult(result);
        } finally {
          this.#guestCall(() => this.#core.wloop_promise_release(p));
        }
        d.resolve(value);
      } catch (e) {
        d.reject(e);
      }
    }
  }

  #checkDeadlock(): void {
    if (this.#options.detectDeadlock === false) return;
    if (this.#guestPending.size === 0 || this.#hostOps.size > 0) return;
    const err = new WloopError(Category.DEADLOCK, 0, "guest is waiting but no host operation is pending");
    for (const [p, d] of this.#guestPending) {
      this.#guestPending.delete(p);
      d.cleanup?.();
      this.#guestCall(() => this.#core.wloop_cancel(p));
      d.reject(err);
    }
  }

  /** Host operation finished → deliver it to the Guest on the next pump. */
  #complete(promise: bigint, value: unknown, failed: boolean): void {
    if (!this.#hostOps.delete(promise)) return; // the Guest already cancelled
    this.#completions.push({ promise, value, failed });
    this.#schedulePump();
  }

  /** Registers a new Host promise and creates a PROMISE_H TV. */
  #startHostOp(op: HostOp): bigint {
    const id = this.#nextHostId;
    this.#nextHostId = id >= 0xffffffff ? 1 : id + 1;
    const tv = makeTv(Kind.PROMISE_H, 0, 1, id);
    this.#hostOps.set(tv, op);
    return tv;
  }

  #failAll(err: WloopError): void {
    for (const d of this.#guestPending.values()) {
      d.cleanup?.();
      d.reject(err);
    }
    this.#guestPending.clear();
    for (const op of this.#hostOps.values()) op.cancel();
    this.#hostOps.clear();
    this.#completions = [];
    this.#settled = [];
    this.#cancels = [];
  }

  // -------------------------------------------------------------------------
  // Wiring
  // -------------------------------------------------------------------------

  #attach(instance: WebAssembly.Instance): void {
    this.#instance = instance;
    const ex = instance.exports as Record<string, unknown>;
    if (!(ex.memory instanceof WebAssembly.Memory)) throw WloopError.notFound('guest does not export "memory"');
    for (const n of CORE_EXPORTS) {
      if (typeof ex[n] !== "function") throw WloopError.notFound(`guest does not export "${n}" (is it built with the wloop crate?)`);
    }
    this.#core = ex as unknown as CoreExports;
    this.#memory = ex.memory;
    const memory = ex.memory;
    this.#pages = new PageManager(
      {
        pages: () => memory.buffer.byteLength / PAGE,
        grow: (d) => {
          try {
            memory.grow(d);
            return true;
          } catch {
            return false;
          }
        },
      },
      { maxPages: this.#options.maxPages },
    );

    // Reactor initialization (spec 4.1): static constructors, e.g. wasi-libc's, run before anything else.
    if (typeof ex._initialize === "function") this.#guestCall(ex._initialize as () => void);

    const abi = this.#core.wloop_abi_version();
    if (abi !== ABI_VERSION) throw new WloopError(Category.NOT_FOUND, 0, `guest ABI version ${abi} is not supported (host: ${ABI_VERSION})`);

    for (const [name, v] of Object.entries(ex)) {
      if (typeof v === "function" && !name.startsWith("wloop_") && name !== "_initialize") {
        this.#userExports.set(name, v as (...args: bigint[]) => bigint);
      }
    }

    const init = fromRaw(this.#guestCall(() => this.#core.wloop_init()));
    if (splitTv(init).kind === Kind.ERROR) this.#takeResult(init);
  }

  #buildImports(): WebAssembly.Imports {
    const core: Record<string, Function> = {
      page_alloc: (n: number, a: number) => this.#pages.alloc(n, a),
      page_free: (addr: number, n: number) => this.#pages.free(addr, n),
      log: (level: number, msg: bigint) => {
        const text = this.#borrowedString(msg);
        (this.#options.log ?? defaultLog)(Math.min(Math.max(level, 0), 4) as LogLevel, text);
      },
      abort: (msg: bigint) => {
        this.#abortMessage = this.#borrowedString(msg);
      },
      promise_settled: (p: bigint) => {
        this.#settled.push(fromRaw(p));
      },
      cancel: (p: bigint) => {
        const tv = fromRaw(p);
        const op = this.#hostOps.get(tv);
        if (!op) return;
        this.#hostOps.delete(tv);
        // The Guest is running, so user code (abort listeners) runs later.
        queueMicrotask(() => op.cancel());
      },
      timer: (ms: number) => {
        let handle: ReturnType<typeof setTimeout> | undefined;
        const tv = this.#startHostOp({ cancel: () => clearTimeout(handle) });
        handle = setTimeout(() => this.#complete(tv, undefined, false), Math.max(0, ms >>> 0));
        return tv;
      },
      now: () => BigInt(Math.floor(performance.now())),
    };

    if (WebAssembly.Module.exports(this.module).some((e) => e.name === "_start")) {
      throw WloopError.invalidArgument("guest exports _start: WASI command modules are not supported, build a reactor (crate-type cdylib)");
    }
    const self = this;
    const memoryEnv = (what: string): RawImportEnv => ({
      get memory() {
        if (!self.#memory) throw WloopError.invalidArgument(`${what}: guest memory is not available yet`);
        return self.#memory;
      },
    });
    const rawOpt = this.#options.rawImports;
    const raw = (typeof rawOpt === "function" ? rawOpt(memoryEnv("rawImports")) : rawOpt) ?? {};
    if (Object.hasOwn(raw, "wloop")) throw WloopError.invalidArgument('rawImports cannot replace the runtime module "wloop"');
    const wasi = this.#options.wasi;
    if (wasi) {
      if (Object.hasOwn(raw, WASI_MODULE)) throw WloopError.invalidArgument(`set either wasi or rawImports.${WASI_MODULE}, not both`);
      validateWasiOptions(wasi);
    }

    const imports: Record<string, Record<string, unknown>> = { wloop: {} };
    const missing: string[] = [];
    const wasiNames: string[] = [];
    for (const d of WebAssembly.Module.imports(this.module)) {
      if (Object.hasOwn(raw, d.module)) {
        const v = (raw[d.module] as Record<string, unknown>)[d.name];
        if (v === undefined) missing.push(`${d.module}.${d.name} (rawImports)`);
        else (imports[d.module] ??= {})[d.name] = v;
        continue;
      }
      if (d.kind !== "function") continue;
      if (d.module === WASI_MODULE) {
        if (!wasi) {
          if (!wasiNames.length) missing.push(`${WASI_MODULE}.* (WASI is off: set the wasi option)`);
        }
        wasiNames.push(d.name);
        continue;
      }
      if (d.module === "wloop") {
        const f = core[d.name];
        if (!f) missing.push(`wloop.${d.name} (unsupported runtime import; newer ABI?)`);
        else imports.wloop[d.name] = f;
        continue;
      }
      const impl = this.#options.imports?.[d.module]?.[d.name];
      if (typeof impl !== "function") {
        missing.push(`${d.module}.${d.name}`);
        continue;
      }
      (imports[d.module] ??= {})[d.name] = this.#wrapImport(d.module, d.name, impl);
    }
    if (missing.length) throw WloopError.notFound(`missing imports: ${missing.join(", ")}`);
    if (wasi && wasiNames.length) {
      const log = this.#options.log ?? defaultLog;
      imports[WASI_MODULE] = wasiImports(
        wasiNames,
        {
          view: () => this.#refresh().view,
          bytes: () => this.#refresh().bytes,
          line: (fd, text) => log(fd === 1 ? 2 : 3, text),
        },
        wasi,
        wasi.overrides?.(memoryEnv("wasi.overrides")),
      );
    }
    return imports as WebAssembly.Imports;
  }

  /** Wraps a user Host function in the TV ABI. This function never throws unless the Guest trapped. */
  #wrapImport(module: string, name: string, impl: HostFunction): (...raw: bigint[]) => bigint {
    return (...raw: bigint[]) => {
      try {
        let args: unknown[];
        try {
          args = raw.map((r) => decode(this.#mem, fromRaw(r)));
        } catch (e) {
          return encodeHostError(this.#mem, e);
        }
        let controller: AbortController | undefined;
        const ctx: HostCallContext = {
          module,
          name,
          get signal() {
            return (controller ??= new AbortController()).signal;
          },
        };
        let result: unknown;
        try {
          result = impl(...args, ctx);
        } catch (e) {
          return encodeHostError(this.#mem, e);
        }
        if (isThenable(result)) {
          const tv = this.#startHostOp({
            cancel: () => controller?.abort(new WloopError(Category.CANCELLED, 0, `${module}.${name} cancelled by guest`)),
          });
          result.then(
            (v) => this.#complete(tv, v, false),
            (e) => this.#complete(tv, e, true),
          );
          return tv;
        }
        try {
          return encode(this.#mem, result);
        } catch (e) {
          return encodeHostError(this.#mem, e);
        }
      } catch {
        return errorInline(Category.HOST, 0);
      } finally {
        // If a nested Guest call (allocation etc.) trapped, Guest execution must not continue: unwind with an exception.
        if (this.#poisoned) throw this.#poisoned;
      }
    };
  }

  #borrowedString(tv: bigint): string {
    try {
      const v = decode(this.#mem, fromRaw(tv));
      return typeof v === "string" ? v : String(v);
    } catch {
      return "<undecodable message>";
    }
  }

  #alloc(size: number, align: number): number {
    const p = this.#guestCall(() => this.#core.wloop_alloc(size, align)) >>> 0;
    if (p === 0 && size !== 0) throw WloopError.oom(`guest allocation of ${size} bytes failed`);
    return p;
  }

  /** Runs Guest code. On a trap or a fatal Host-side error, marks the instance poisoned. */
  #guestCall<R>(f: () => R): R {
    this.#checkUsable();
    // Reentrant alloc/free calls from inside imports (R1) are allowed.
    const nested = this.#inGuest;
    this.#inGuest = true;
    try {
      return f();
    } catch (e) {
      throw this.#poison(e);
    } finally {
      this.#inGuest = nested;
    }
  }

  #poison(e: unknown): WloopError {
    if (this.#poisoned) return this.#poisoned;
    let msg: string;
    if (this.#abortMessage !== undefined) msg = `guest panicked: ${this.#abortMessage}`;
    else if (e instanceof PageError) msg = `guest violated the page protocol: ${e.message}`;
    else if (e instanceof WasiExit) msg = e.message;
    else if (e instanceof WebAssembly.RuntimeError) msg = `guest trapped: ${e.message}`;
    else msg = `guest failed: ${e instanceof Error ? e.message : String(e)}`;
    const err = WloopError.trap(msg, e);
    this.#poisoned = err;
    this.#failAll(err);
    return err;
  }

  #checkUsable(): void {
    if (this.#poisoned) {
      throw WloopError.trap(`instance is poisoned (${this.#poisoned.message})`, this.#poisoned);
    }
  }

  #refresh(): { bytes: Uint8Array; view: DataView } {
    // After memory.grow the old ArrayBuffer is detached, so rebuild the views if the buffer changed.
    const buf = this.#memory.buffer;
    if (this.#bytes.buffer !== buf) {
      this.#bytes = new Uint8Array(buf);
      this.#view = new DataView(buf);
    }
    return { bytes: this.#bytes, view: this.#view };
  }
}

function cancelledError(signal: AbortSignal): WloopError {
  const reason = signal.reason;
  const msg = reason instanceof Error ? reason.message : reason !== undefined ? String(reason) : "cancelled";
  const category = reason instanceof DOMException && reason.name === "TimeoutError" ? Category.TIMEOUT : Category.CANCELLED;
  return new WloopError(category, 0, msg, { cause: reason });
}
