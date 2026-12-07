// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package kr.jclab.wloop

// WASI preview 1 for wasm32-wasip1 guests (spec/ABI.md Appendix E).
//
// WASI is off unless WloopConfig.wasi is set (or WloopConfig.rawImports supplies wasi_snapshot_preview1 itself). When
// it is on and the guest imports wasi_snapshot_preview1, each instance gets Chicory's implementation with the
// arguments, environment and stdin of the WasiConfig, stdout/stderr lines sent to the log (INFO/WARN) unless streams
// are given, the system clock, SecureRandom, and no files. WasiConfig.configure can change any of that. proc_exit
// ends the instance as a trap.

import com.dylibso.chicory.wasi.WasiExitException
import com.dylibso.chicory.wasi.WasiOptions
import com.dylibso.chicory.wasi.WasiPreview1
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.time.Clock

internal const val WASI_MODULE = "wasi_snapshot_preview1"

/** Names Chicory implements, for the missing-import check at module creation. */
internal val WASI_FUNCTIONS: Set<String> by lazy {
    WasiPreview1.builder().build().use { w -> w.toHostFunctions().map { it.name() }.toSet() }
}

/**
 * Turns on WASI preview 1 for guests that import `wasi_snapshot_preview1` (wasm32-wasip1). Every property is optional:
 * `wasi { }` gives no arguments, no environment, an empty stdin, stdout/stderr to the log, the system clock,
 * SecureRandom and no files. It applies to every instance of the module.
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
     * Adjusts each instance's Chicory options after the settings above: for example `withDirectory` to give the guest
     * files, `withStdin` for a stream, or `withClock`/`withRandom` for fixed values.
     */
    var configure: WasiOptions.Builder.() -> Unit = {}

    internal fun validate() {
        for (a in args) if ('\u0000' in a) throw WloopException.invalidArgument("wasi.args: \"$a\" contains NUL")
        for ((k, v) in env) {
            if (k.isEmpty() || '=' in k || '\u0000' in k || '\u0000' in v) {
                throw WloopException.invalidArgument("wasi.env: invalid entry \"$k\"=\"$v\"")
            }
        }
    }
}

internal fun newWasi(config: WasiConfig, stdout: OutputStream, stderr: OutputStream): WasiPreview1 {
    val options = WasiOptions.builder()
        .withArguments(config.args)
        .withStdin(ByteArrayInputStream(config.stdin))
        .withStdout(config.stdout ?: stdout)
        .withStderr(config.stderr ?: stderr)
        .withRandom(SecureRandom())
        .withClock(Clock.systemUTC())
        .withThrowOnExit0(true)
    for ((k, v) in config.env) options.withEnvironment(k, v)
    config.configure(options)
    return WasiPreview1.builder().withOptions(options.build()).build()
}

internal fun procExitMessage(cause: Throwable): String? =
    generateSequence(cause) { it.cause }.filterIsInstance<WasiExitException>().firstOrNull()
        ?.let { "guest called proc_exit(${it.exitCode()})" }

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
