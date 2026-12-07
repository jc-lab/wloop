// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// WASI preview 1 for wasm32-wasip1 guests (spec/ABI.md Appendix E), in plain JS so it runs in Node and browsers alike.
//
// WASI is off unless the `wasi` option is set. Each instance then gets the arguments, environment and stdin of
// those options, stdout/stderr lines sent to the log (info/warn) unless sinks are given, the system clocks,
// crypto.getRandomValues, and no files. proc_exit ends the instance as a trap. Functions outside that subset return
// ENOSYS unless `wasi.overrides` supplies them. To implement WASI entirely yourself, supply the whole
// `wasi_snapshot_preview1` module through `rawImports` instead.

import { WloopError } from "./errors.ts";

export const WASI_MODULE = "wasi_snapshot_preview1";

const ESUCCESS = 0;
const EBADF = 8;
const EINVAL = 28;
const ENOSYS = 52;
const ESPIPE = 70;

const FILETYPE_CHARACTER_DEVICE = 2;
const RIGHTS_FD_READ = 1n << 1n;
const RIGHTS_FD_WRITE = 1n << 6n;
const EVENTTYPE_CLOCK = 0;
const SUBCLOCKFLAG_ABSTIME = 1;

/** crypto.getRandomValues fills at most 64 KiB per call. */
const GET_RANDOM_VALUES_LIMIT = 65_536;
/** Longest partial line kept before it is logged without a newline. */
const MAX_LOG_LINE = 64 * 1024;

/** Thrown by proc_exit to unwind the guest. */
export class WasiExit extends Error {
  readonly code: number;

  constructor(code: number) {
    super(`guest called proc_exit(${code})`);
    this.name = "WasiExit";
    this.code = code;
  }
}

/** Turns on WASI preview 1 for guests that import `wasi_snapshot_preview1` (wasm32-wasip1). Every field is optional. */
export interface WasiOptions {
  /** Command-line arguments (`args_get`). By convention the first one is the program name. Default: none. */
  args?: readonly string[];
  /** Environment (`environ_get`), in the object's key order. Default: none. */
  env?: Readonly<Record<string, string>>;
  /** What each instance reads from fd 0, from the start. Default: empty. */
  stdin?: Uint8Array | string;
  /** Receives fd 1 output as written (a copy). Default: each line goes to `log` at info. */
  stdout?: (data: Uint8Array) => void;
  /** Receives fd 2 output as written (a copy). Default: each line goes to `log` at warn. */
  stderr?: (data: Uint8Array) => void;
  /**
   * Replaces or adds `wasi_snapshot_preview1` functions, built once per instance like a `rawImports` builder: e.g.
   * a fixed `clock_time_get`, or `path_open` and friends to give the guest files. The rest keep the built-in
   * behaviour. Read `env.memory` when a function runs, not while building: it exists only after instantiation.
   */
  overrides?: (env: { readonly memory: WebAssembly.Memory }) => Record<string, Function>;
}

/** Checks `wasi` options before instantiation. */
export function validateWasiOptions(o: WasiOptions): void {
  for (const a of o.args ?? []) {
    if (typeof a !== "string" || a.includes("\0")) throw WloopError.invalidArgument(`wasi.args: invalid argument ${JSON.stringify(a)}`);
  }
  for (const [k, v] of Object.entries(o.env ?? {})) {
    if (k === "" || /[=\0]/.test(k) || typeof v !== "string" || v.includes("\0")) {
      throw WloopError.invalidArgument(`wasi.env: invalid entry ${JSON.stringify(k)}=${JSON.stringify(v)}`);
    }
  }
}

export interface WasiHost {
  /** The guest memory as a DataView (re-read after every possible memory.grow). */
  view(): DataView;
  bytes(): Uint8Array;
  /** Receives one stdout (fd 1) or stderr (fd 2) line without its newline. */
  line(fd: 1 | 2, text: string): void;
}

/** Splits fd_write output into lines. */
class LineBuffer {
  #chunks: Uint8Array[] = [];
  #size = 0;
  readonly #decoder = new TextDecoder();

  readonly emit: (text: string) => void;

  constructor(emit: (text: string) => void) {
    this.emit = emit;
  }

  write(data: Uint8Array): void {
    let start = 0;
    for (let i = data.indexOf(10); i >= 0; i = data.indexOf(10, start)) {
      this.#push(data.subarray(start, i));
      this.flush(true);
      start = i + 1;
    }
    this.#push(data.subarray(start));
    if (this.#size >= MAX_LOG_LINE) this.flush();
  }

  flush(force = false): void {
    if (!force && this.#size === 0) return;
    const all = new Uint8Array(this.#size);
    let off = 0;
    for (const c of this.#chunks) {
      all.set(c, off);
      off += c.length;
    }
    this.#chunks = [];
    this.#size = 0;
    this.emit(this.#decoder.decode(all));
  }

  #push(part: Uint8Array): void {
    if (part.length === 0) return;
    this.#chunks.push(part.slice());
    this.#size += part.length;
  }
}

function sleepSync(ms: number): void {
  if (ms <= 0) return;
  try {
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
  } catch {
    // Blocking is not allowed here (a browser main thread): return early rather than spin.
  }
}

const realtimeNs = (): bigint => BigInt(Math.round((performance.timeOrigin + performance.now()) * 1e6));
const monotonicNs = (): bigint => BigInt(Math.round(performance.now() * 1e6));

/** Builds the functions for the `wasi_snapshot_preview1` names the module imports. */
export function wasiImports(
  names: Iterable<string>,
  host: WasiHost,
  options: WasiOptions,
  overrides: Record<string, Function> = {},
): Record<string, Function> {
  const sink = (fd: 1 | 2, custom: ((data: Uint8Array) => void) | undefined) => {
    if (custom) return { write: (d: Uint8Array) => custom(d.slice()) };
    return new LineBuffer((t) => host.line(fd, t));
  };
  const out = [sink(1, options.stdout), sink(2, options.stderr)];
  const encoder = new TextEncoder();
  const stdin = typeof options.stdin === "string" ? encoder.encode(options.stdin) : (options.stdin ?? new Uint8Array());
  let stdinPos = 0;
  const clock = (id: number): bigint | undefined => (id === 0 ? realtimeNs() : id <= 3 ? monotonicNs() : undefined);
  // NUL-terminated strings for args_get / environ_get.
  const strings = (list: string[]) => {
    const encoded = list.map((x) => encoder.encode(x + "\0"));
    const size = encoded.reduce((n, e) => n + e.length, 0);
    return {
      sizes: (countPtr: number, sizePtr: number) => {
        const v = host.view();
        v.setUint32(countPtr, encoded.length, true);
        v.setUint32(sizePtr, size, true);
        return ESUCCESS;
      },
      get: (ptrs: number, buf: number) => {
        const v = host.view();
        const b = host.bytes();
        for (const [i, e] of encoded.entries()) {
          v.setUint32(ptrs + i * 4, buf, true);
          b.set(e, buf);
          buf += e.length;
        }
        return ESUCCESS;
      },
    };
  };
  const args = strings([...(options.args ?? [])]);
  const environ = strings(Object.entries(options.env ?? {}).map(([k, v]) => `${k}=${v}`));

  const impl: Record<string, Function> = {
    args_sizes_get: args.sizes,
    environ_sizes_get: environ.sizes,
    args_get: args.get,
    environ_get: environ.get,
    clock_res_get: (id: number, out: number) => {
      if (clock(id) === undefined) return EINVAL;
      host.view().setBigUint64(out, 1000n, true);
      return ESUCCESS;
    },
    clock_time_get: (id: number, _precision: bigint, out: number) => {
      const t = clock(id);
      if (t === undefined) return EINVAL;
      host.view().setBigUint64(out, t, true);
      return ESUCCESS;
    },
    random_get: (buf: number, len: number) => {
      for (let off = 0; off < len; off += GET_RANDOM_VALUES_LIMIT) {
        // getRandomValues does not accept views of a shared buffer, so fill a copy.
        const chunk = new Uint8Array(Math.min(GET_RANDOM_VALUES_LIMIT, len - off));
        crypto.getRandomValues(chunk);
        host.bytes().set(chunk, buf + off);
      }
      return ESUCCESS;
    },
    fd_write: (fd: number, iovs: number, iovsLen: number, nwritten: number) => {
      if (fd !== 1 && fd !== 2) return EBADF;
      const v = host.view();
      let total = 0;
      for (let i = 0; i < iovsLen; i++) {
        const ptr = v.getUint32(iovs + i * 8, true);
        const len = v.getUint32(iovs + i * 8 + 4, true);
        out[fd - 1]!.write(host.bytes().subarray(ptr, ptr + len));
        total += len;
      }
      host.view().setUint32(nwritten, total, true);
      return ESUCCESS;
    },
    fd_read: (fd: number, iovs: number, iovsLen: number, nread: number) => {
      if (fd !== 0) return EBADF;
      const v = host.view();
      let total = 0;
      for (let i = 0; i < iovsLen && stdinPos < stdin.length; i++) {
        const ptr = v.getUint32(iovs + i * 8, true);
        const len = v.getUint32(iovs + i * 8 + 4, true);
        const part = stdin.subarray(stdinPos, stdinPos + len);
        host.bytes().set(part, ptr);
        stdinPos += part.length;
        total += part.length;
      }
      host.view().setUint32(nread, total, true);
      return ESUCCESS;
    },
    fd_close: (fd: number) => (fd <= 2 ? ESUCCESS : EBADF),
    fd_seek: (fd: number) => (fd <= 2 ? ESPIPE : EBADF),
    fd_fdstat_get: (fd: number, out: number) => {
      if (fd > 2) return EBADF;
      const v = host.view();
      v.setUint8(out, FILETYPE_CHARACTER_DEVICE);
      v.setUint16(out + 2, 0, true);
      v.setBigUint64(out + 8, fd === 0 ? RIGHTS_FD_READ : RIGHTS_FD_WRITE, true);
      v.setBigUint64(out + 16, 0n, true);
      return ESUCCESS;
    },
    // wasi-libc probes preopens from fd 3 until EBADF.
    fd_prestat_get: () => EBADF,
    fd_prestat_dir_name: () => EBADF,
    proc_exit: (code: number) => {
      throw new WasiExit(code >>> 0);
    },
    sched_yield: () => ESUCCESS,
    poll_oneoff: (inPtr: number, outPtr: number, nsubs: number, neventsPtr: number) => {
      // Clock subscriptions sleep until the earliest deadline; stdio subscriptions are always ready.
      let v = host.view();
      let wait = Infinity;
      const deadlines: (bigint | undefined)[] = []; // per subscription, on its clock; undefined = stdio
      for (let i = 0; i < nsubs; i++) {
        const s = inPtr + i * 48;
        if (v.getUint8(s + 8) !== EVENTTYPE_CLOCK) {
          deadlines.push(undefined);
          wait = 0;
          continue;
        }
        const id = v.getUint32(s + 16, true);
        const timeout = v.getBigUint64(s + 24, true);
        const now = clock(id) ?? monotonicNs();
        const deadline = v.getUint16(s + 40, true) & SUBCLOCKFLAG_ABSTIME ? timeout : now + timeout;
        deadlines.push(deadline);
        wait = Math.min(wait, Number(deadline > now ? deadline - now : 0n) / 1e6);
      }
      if (Number.isFinite(wait)) sleepSync(wait);
      v = host.view();
      const ready: number[] = [];
      for (let i = 0; i < nsubs; i++) {
        const d = deadlines[i];
        if (d === undefined || d <= (clock(v.getUint32(inPtr + i * 48 + 16, true)) ?? monotonicNs())) ready.push(i);
      }
      // If sleepSync could not block (a browser main thread), report the nearest clock as fired anyway.
      if (ready.length === 0 && nsubs > 0) {
        let best = 0;
        for (let i = 1; i < nsubs; i++) if (deadlines[i]! < deadlines[best]!) best = i;
        ready.push(best);
      }
      let n = 0;
      for (const i of ready) {
        const s = inPtr + i * 48;
        const e = outPtr + n++ * 32;
        v.setBigUint64(e, v.getBigUint64(s, true), true); // userdata
        v.setUint16(e + 8, ESUCCESS, true);
        v.setUint8(e + 10, v.getUint8(s + 8));
        v.setBigUint64(e + 16, 0n, true);
        v.setUint16(e + 24, 0, true);
      }
      v.setUint32(neventsPtr, n, true);
      return ESUCCESS;
    },
  };

  const fns: Record<string, Function> = {};
  for (const n of names) fns[n] = overrides[n] ?? impl[n] ?? (() => ENOSYS);
  return fns;
}
