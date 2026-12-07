// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

import { Category, categoryName } from "./tv.ts";

/** An error that crosses the boundary. Maps 1:1 to an ERROR TV (spec/ABI.md 2.5). */
export class WloopError extends Error {
  readonly category: number;
  readonly code: number;
  /**
   * Structured detail (ErrorRecord.detail), e.g. an object for a JSON STRUCT. undefined if there is none.
   * Set it when throwing from a Host function to send it to the Guest.
   */
  readonly detail: unknown;

  constructor(category: number, code: number, message?: string, options?: { cause?: unknown; detail?: unknown }) {
    super(message ?? `${categoryName(category)}(${code})`, options);
    this.name = "WloopError";
    this.category = category;
    this.code = code;
    this.detail = options?.detail;
  }

  get categoryName(): string {
    return categoryName(this.category);
  }

  /** Message sent in the ERROR TV (undefined if the error was created without a message). */
  get wireMessage(): string | undefined {
    return this.message === `${categoryName(this.category)}(${this.code})` ? undefined : this.message;
  }

  static invalidArgument(message: string): WloopError {
    return new WloopError(Category.INVALID_ARGUMENT, 0, message);
  }

  static notFound(message: string): WloopError {
    return new WloopError(Category.NOT_FOUND, 0, message);
  }

  static oom(message: string): WloopError {
    return new WloopError(Category.OOM, 0, message);
  }

  static trap(message: string, cause?: unknown): WloopError {
    return new WloopError(Category.TRAP, 0, message, { cause });
  }

  /** Converts an arbitrary thrown value into a HOST error. */
  static fromHost(e: unknown): WloopError {
    if (e instanceof WloopError) return e;
    const msg = e instanceof Error ? e.message : String(e);
    return new WloopError(Category.HOST, 0, msg, { cause: e });
  }
}
