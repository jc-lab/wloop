// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop instance: loading, import wiring, export calls (spec/ABI.md chapter 4, chapters 7–10).

import { decode, encode, encodeHostError, errorInline, type GuestMemory } from "./codec.ts";
import { WloopError } from "./errors.ts";
import { PageError, PageManager, type PageStats } from "./page-manager.ts";
import { ABI_VERSION, Category, Kind, PAGE, fromRaw, isOwned, splitTv } from "./tv.ts";

/** Host function. Arguments are decoded JS values; the return value is encoded. Throwing produces a HOST error. */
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
}

type CoreExports = {
  memory: WebAssembly.Memory;
  wloop_abi_version: () => number;
  wloop_init: () => bigint;
  wloop_alloc: (size: number, align: number) => number;
  wloop_free: (ptr: number, size: number, align: number) => void;
  wloop_free_tv: (tv: bigint) => void;
};

const CORE_EXPORTS = ["wloop_abi_version", "wloop_init", "wloop_alloc", "wloop_free", "wloop_free_tv"] as const;

function defaultLog(level: LogLevel, message: string): void {
  const line = `[wloop:${LOG_LEVELS[level] ?? level}] ${message}`;
  if (level >= 3) console.error(line);
  else console.log(line);
}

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
  /** Whether an import is currently running (R1). */
  #inImport = false;
  #poisoned: WloopError | undefined;
  #abortMessage: string | undefined;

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

  stats(): PageStats {
    return this.#pages.stats();
  }

  /**
   * Calls a sync export. Arguments are JS values (use `T.u32(…)` etc. to specify a type if needed).
   * Throws WloopError if the Guest returns ERROR.
   */
  call(name: string, ...args: unknown[]): unknown {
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

    const tv = fromRaw(this.#guestCall(() => fn(...encoded)));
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

    const abi = this.#core.wloop_abi_version();
    if (abi !== ABI_VERSION) throw new WloopError(Category.NOT_FOUND, 0, `guest ABI version ${abi} is not supported (host: ${ABI_VERSION})`);

    for (const [name, v] of Object.entries(ex)) {
      if (typeof v === "function" && !name.startsWith("wloop_")) {
        this.#userExports.set(name, v as (...args: bigint[]) => bigint);
      }
    }

    const init = fromRaw(this.#guestCall(() => this.#core.wloop_init()));
    if (splitTv(init).kind === Kind.ERROR) {
      const err = decode(this.#mem, init) as WloopError;
      if (isOwned(init)) this.#mem.freeTv(init);
      throw err;
    }
  }

  #buildImports(): WebAssembly.Imports {
    const core: Record<string, (...a: any[]) => unknown> = {
      page_alloc: (n: number, a: number) => this.#pages.alloc(n, a),
      page_free: (addr: number, n: number) => this.#pages.free(addr, n),
      log: (level: number, msg: bigint) => {
        const text = this.#borrowedString(msg);
        (this.#options.log ?? defaultLog)(Math.min(Math.max(level, 0), 4) as LogLevel, text);
      },
      abort: (msg: bigint) => {
        this.#abortMessage = this.#borrowedString(msg);
      },
    };

    const imports: Record<string, Record<string, Function>> = { wloop: {} };
    const missing: string[] = [];
    for (const d of WebAssembly.Module.imports(this.module)) {
      if (d.kind !== "function") continue;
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
      (imports[d.module] ??= {})[d.name] = this.#wrapImport(impl);
    }
    if (missing.length) throw WloopError.notFound(`missing imports: ${missing.join(", ")}`);
    return imports;
  }

  /** Wraps a user Host function in the TV ABI. This function never throws (throwing would corrupt the Guest). */
  #wrapImport(impl: HostFunction): (...raw: bigint[]) => bigint {
    return (...raw: bigint[]) => {
      const prev = this.#inImport;
      this.#inImport = true;
      try {
        let args: unknown[];
        try {
          args = raw.map((r) => decode(this.#mem, fromRaw(r)));
        } catch (e) {
          return encodeHostError(this.#mem, e);
        }
        let result: unknown;
        try {
          result = impl(...args);
        } catch (e) {
          return encodeHostError(this.#mem, e);
        }
        if (result !== null && typeof (result as PromiseLike<unknown>)?.then === "function") {
          (result as Promise<unknown>).then?.(undefined, () => {}); // prevent unhandled rejection
          return encodeHostError(this.#mem, new WloopError(Category.HOST, 0, "async host functions require wloop ABI phase 2"));
        }
        try {
          return encode(this.#mem, result);
        } catch (e) {
          return encodeHostError(this.#mem, e);
        }
      } catch {
        return errorInline(Category.HOST, 0);
      } finally {
        this.#inImport = prev;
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
    else if (e instanceof WebAssembly.RuntimeError) msg = `guest trapped: ${e.message}`;
    else msg = `guest failed: ${e instanceof Error ? e.message : String(e)}`;
    this.#poisoned = WloopError.trap(msg, e);
    return this.#poisoned;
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

  /** Raw instance (for advanced use and debugging). */
  get instance(): WebAssembly.Instance {
    return this.#instance;
  }

}
