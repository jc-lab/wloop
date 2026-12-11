// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package kr.jclab.wloop

// WASI preview 1 for wasm32-wasip1 guests (spec/ABI.md Appendix E).
//
// WASI is off unless WloopConfig.wasi is set (or WloopConfig.rawImports supplies wasi_snapshot_preview1 itself). When
// it is on and the guest imports wasi_snapshot_preview1, the runtime gives each instance the arguments, environment
// and stdin of the WasiConfig, stdout/stderr lines sent to the log (INFO/WARN) unless streams are given, the system
// clock, secure random bytes, and only the directories listed. proc_exit ends the instance as a trap.

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Path

internal const val WASI_MODULE = "wasi_snapshot_preview1"

/**
 * Turns on WASI preview 1 for guests that import `wasi_snapshot_preview1` (wasm32-wasip1). Every property is optional:
 * `wasi { }` gives no arguments, no environment, an empty stdin, stdout/stderr to the log, the system clock, secure
 * random bytes and no files. It applies to every instance of the module.
 */
class WasiConfig {
    /** Command-line arguments (`args_get`). By convention the first one is the program name. */
    var args: List<String> = emptyList()

    /** Environment (`environ_get`), in the map's iteration order. */
    var env: Map<String, String> = emptyMap()

    /** What each instance reads from fd 0, from the start. */
    var stdin: ByteArray = ByteArray(0)

    /** Receives fd 1 as written. null sends each line to the log at INFO. One stream is shared by every instance. */
    var stdout: OutputStream? = null

    /** Receives fd 2 as written. null sends each line to the log at WARN. One stream is shared by every instance. */
    var stderr: OutputStream? = null

    /**
     * Host directories the guest may use, by the path the guest sees (e.g. `"/data" to Path.of("data")`). Not every
     * runtime supports files: wloop-host-wasmtime rejects a non-empty map at module creation.
     */
    var directories: Map<String, Path> = emptyMap()

    internal fun validate() {
        for (a in args) if ('\u0000' in a) throw WloopException.invalidArgument("wasi.args: \"$a\" contains NUL")
        for ((k, v) in env) {
            if (k.isEmpty() || '=' in k || '\u0000' in k || '\u0000' in v) {
                throw WloopException.invalidArgument("wasi.env: invalid entry \"$k\"=\"$v\"")
            }
        }
    }
}

/** Turns fd_write output into log lines: one call per '\n'-terminated line (without the '\n'). */
internal class LogLineStream(private val level: LogLevel, private val log: (LogLevel, String) -> Unit) : OutputStream() {
    private val buf = ByteArrayOutputStream()

    @Synchronized
    override fun write(b: Int) {
        if (b == '\n'.code) emit() else buf.write(b)
        if (buf.size() >= MAX_LINE) emit()
    }

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        var start = off
        val end = off + len
        for (i in off until end) {
            if (b[i] == '\n'.code.toByte()) {
                buf.write(b, start, i - start)
                emit()
                start = i + 1
            }
        }
        buf.write(b, start, end - start)
        if (buf.size() >= MAX_LINE) emit()
    }

    /** Logs a pending partial line (at close). `flush()` is left a no-op: a partial line waits for its newline. */
    @Synchronized
    fun drain() {
        if (buf.size() > 0) emit()
    }

    private fun emit() {
        log(level, buf.toString(Charsets.UTF_8))
        buf.reset()
    }

    private companion object {
        /** Longest partial line kept before it is logged without a newline. */
        const val MAX_LINE = 64 * 1024
    }
}
