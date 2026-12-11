// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// WASI preview 1 for wasm32-wasip1 guests on Wasmtime (spec/ABI.md Appendix E), written against WasmMemory so the
// native layer stays free of WASI. It gives what WasiConfig describes: arguments, environment, stdin from bytes,
// stdout/stderr to streams, the clocks, secure random bytes and proc_exit. There is no file system (no preopened
// directories): every path and file call fails with EBADF, sockets with ENOSYS.
package kr.jclab.wloop.wasmtime

import kr.jclab.wloop.WasmHostFunction
import kr.jclab.wloop.WasmMemory
import kr.jclab.wloop.spi.ProcExitException
import kr.jclab.wloop.spi.WasiSetup
import java.io.OutputStream
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.TimeUnit

internal class Wasi(setup: WasiSetup) {
    private val config = setup.config
    private val args: List<ByteArray> = config.args.map { it.toByteArray(Charsets.UTF_8) }
    private val env: List<ByteArray> = config.env.map { (k, v) -> "$k=$v".toByteArray(Charsets.UTF_8) }
    private val stdin = config.stdin
    private var stdinPos = 0
    private val stdout: OutputStream = config.stdout ?: setup.stdout
    private val stderr: OutputStream = config.stderr ?: setup.stderr
    private val random = SecureRandom()
    private val closed = BooleanArray(3)

    fun function(name: String): WasmHostFunction? {
        if (name == "proc_exit") return WasmHostFunction { _, a -> throw ProcExitException(a[0].toInt()) }
        val f: ((WasmMemory, LongArray) -> Int) = when (name) {
            "args_sizes_get" -> { m, a -> sizes(m, a, args) }
            "args_get" -> { m, a -> strings(m, a, args) }
            "environ_sizes_get" -> { m, a -> sizes(m, a, env) }
            "environ_get" -> { m, a -> strings(m, a, env) }
            "clock_res_get" -> { m, a -> clockRes(m, a) }
            "clock_time_get" -> { m, a -> clockTime(m, a) }
            "random_get" -> { m, a -> randomGet(m, a) }
            "sched_yield" -> { _, _ -> Thread.yield(); SUCCESS }
            "fd_write" -> { m, a -> fdWrite(m, a) }
            "fd_read" -> { m, a -> fdRead(m, a) }
            "fd_close" -> { _, a -> fdClose(a[0].toInt()) }
            "fd_fdstat_get" -> { m, a -> fdstat(m, a) }
            "fd_filestat_get" -> { m, a -> filestat(m, a) }
            "fd_seek", "fd_tell" -> { _, a -> if (stdio(a[0].toInt())) SPIPE else BADF }
            "fd_sync", "fd_datasync" -> { _, a -> if (stdio(a[0].toInt())) flush(a[0].toInt()) else BADF }
            "fd_fdstat_set_flags", "fd_fdstat_set_rights", "fd_advise", "fd_allocate", "fd_filestat_set_size",
            "fd_filestat_set_times", "fd_pread", "fd_pwrite", "fd_readdir" -> { _, a -> if (stdio(a[0].toInt())) NOTSUP else BADF }
            "poll_oneoff" -> { m, a -> poll(m, a) }
            "proc_raise", "sock_accept", "sock_recv", "sock_send", "sock_shutdown" -> { _, _ -> NOSYS }
            in FUNCTIONS -> { _, _ -> BADF } // fd_prestat_*, fd_renumber, path_*: no preopened directories
            else -> return null
        }
        return WasmHostFunction { m, a -> longArrayOf(f(m, a).toLong()) }
    }

    private fun stdio(fd: Int) = fd in 0..2 && !closed[fd]

    private fun u32(v: Long) = v.toInt()

    private fun sizes(m: WasmMemory, a: LongArray, items: List<ByteArray>): Int {
        m.writeI32(u32(a[0]), items.size)
        m.writeI32(u32(a[1]), items.sumOf { it.size + 1 })
        return SUCCESS
    }

    private fun strings(m: WasmMemory, a: LongArray, items: List<ByteArray>): Int {
        var ptrs = u32(a[0])
        var buf = u32(a[1])
        for (s in items) {
            m.writeI32(ptrs, buf)
            ptrs += 4
            m.write(buf, s)
            m.writeByte(buf + s.size, 0)
            buf += s.size + 1
        }
        return SUCCESS
    }

    private fun clockRes(m: WasmMemory, a: LongArray): Int {
        if (a[0].toInt() !in 0..3) return INVAL
        m.writeLong(u32(a[1]), if (a[0].toInt() == CLOCK_REALTIME) 1_000L else 1L)
        return SUCCESS
    }

    private fun clockTime(m: WasmMemory, a: LongArray): Int {
        val t = when (a[0].toInt()) {
            CLOCK_REALTIME -> Instant.now().let { it.epochSecond * 1_000_000_000L + it.nano }
            CLOCK_MONOTONIC, 2, 3 -> System.nanoTime()
            else -> return INVAL
        }
        m.writeLong(u32(a[2]), t)
        return SUCCESS
    }

    private fun randomGet(m: WasmMemory, a: LongArray): Int {
        val b = ByteArray(u32(a[1]))
        random.nextBytes(b)
        m.write(u32(a[0]), b)
        return SUCCESS
    }

    /** iovec: (buf u32, len u32). */
    private fun fdWrite(m: WasmMemory, a: LongArray): Int {
        val fd = a[0].toInt()
        val out = when {
            fd == 1 && !closed[1] -> stdout
            fd == 2 && !closed[2] -> stderr
            fd == 0 && !closed[0] -> return BADF
            else -> return BADF
        }
        var total = 0
        for (i in 0 until u32(a[2])) {
            val iov = u32(a[1]) + i * 8
            val len = m.readInt(iov + 4)
            if (len == 0) continue
            out.write(m.readBytes(m.readInt(iov), len))
            total += len
        }
        m.writeI32(u32(a[3]), total)
        return SUCCESS
    }

    private fun fdRead(m: WasmMemory, a: LongArray): Int {
        if (a[0].toInt() != 0 || closed[0]) return BADF
        var total = 0
        for (i in 0 until u32(a[2])) {
            val iov = u32(a[1]) + i * 8
            val n = minOf(m.readInt(iov + 4), stdin.size - stdinPos)
            if (n <= 0) break
            m.write(m.readInt(iov), stdin, stdinPos, n)
            stdinPos += n
            total += n
        }
        m.writeI32(u32(a[3]), total)
        return SUCCESS
    }

    private fun fdClose(fd: Int): Int {
        if (!stdio(fd)) return BADF
        closed[fd] = true
        return SUCCESS
    }

    private fun flush(fd: Int): Int {
        if (fd == 1) stdout.flush() else if (fd == 2) stderr.flush()
        return SUCCESS
    }

    /** fdstat: filetype u8, flags u16 @2, rights_base u64 @8, rights_inheriting u64 @16. */
    private fun fdstat(m: WasmMemory, a: LongArray): Int {
        if (!stdio(a[0].toInt())) return BADF
        val p = u32(a[1])
        m.write(p, ByteArray(24))
        m.writeByte(p, FILETYPE_CHARACTER_DEVICE)
        m.writeLong(p + 8, if (a[0].toInt() == 0) RIGHTS_FD_READ or RIGHTS_POLL else RIGHTS_FD_WRITE or RIGHTS_POLL)
        return SUCCESS
    }

    /** filestat: dev, ino, filetype u8 @16, nlink @24, size @32, atim, mtim, ctim (64 bytes). */
    private fun filestat(m: WasmMemory, a: LongArray): Int {
        if (!stdio(a[0].toInt())) return BADF
        val p = u32(a[1])
        m.write(p, ByteArray(64))
        m.writeByte(p + 16, FILETYPE_CHARACTER_DEVICE)
        return SUCCESS
    }

    /**
     * Subscriptions (48 bytes): userdata u64, tag u8 @8, then for a clock: id u32 @16, timeout u64 @24, flags u16 @40;
     * for fd_read/fd_write: fd u32 @16. Events (32 bytes): userdata u64, error u16 @8, type u8 @10, nbytes u64 @16.
     * stdio is always ready; otherwise the loop thread sleeps until the earliest clock.
     */
    private fun poll(m: WasmMemory, a: LongArray): Int {
        val inp = u32(a[0])
        val outp = u32(a[1])
        val n = u32(a[2])
        if (n == 0) return INVAL
        var events = 0
        var earliest = -1
        var earliestNs = Long.MAX_VALUE
        fun event(userdata: Long, error: Int, type: Int, nbytes: Long) {
            val e = outp + events * 32
            m.write(e, ByteArray(32))
            m.writeLong(e, userdata)
            m.writeByte(e + 8, error.toByte())
            m.writeByte(e + 10, type.toByte())
            m.writeLong(e + 16, nbytes)
            events++
        }
        for (i in 0 until n) {
            val s = inp + i * 48
            val userdata = m.readLong(s)
            when (val tag = m.read(s + 8).toInt()) {
                EVENT_CLOCK -> {
                    val timeout = m.readLong(s + 24)
                    val absolute = (m.readInt(s + 40) and 1) != 0
                    val ns = if (!absolute) timeout else when (m.readInt(s + 16)) {
                        CLOCK_REALTIME -> timeout - Instant.now().let { it.epochSecond * 1_000_000_000L + it.nano }
                        else -> timeout - System.nanoTime()
                    }
                    if (ns < earliestNs) {
                        earliestNs = ns
                        earliest = i
                    }
                }
                EVENT_FD_READ, EVENT_FD_WRITE -> {
                    val fd = m.readInt(s + 16)
                    when {
                        !stdio(fd) -> event(userdata, BADF, tag, 0)
                        tag == EVENT_FD_READ && fd == 0 -> event(userdata, SUCCESS, tag, (stdin.size - stdinPos).toLong())
                        else -> event(userdata, SUCCESS, tag, 0)
                    }
                }
                else -> return INVAL
            }
        }
        if (events == 0 && earliest >= 0) {
            if (earliestNs > 0) TimeUnit.NANOSECONDS.sleep(earliestNs)
            event(m.readLong(inp + earliest * 48), SUCCESS, EVENT_CLOCK, 0)
        }
        m.writeI32(u32(a[3]), events)
        return SUCCESS
    }

    companion object {
        const val SUCCESS = 0
        const val BADF = 8
        const val INVAL = 28
        const val NOSYS = 52
        const val NOTSUP = 58
        const val SPIPE = 70

        const val CLOCK_REALTIME = 0
        const val CLOCK_MONOTONIC = 1
        const val FILETYPE_CHARACTER_DEVICE: Byte = 2
        const val EVENT_CLOCK = 0
        const val EVENT_FD_READ = 1
        const val EVENT_FD_WRITE = 2
        const val RIGHTS_FD_READ = 1L shl 1
        const val RIGHTS_FD_WRITE = 1L shl 6
        const val RIGHTS_POLL = 1L shl 27

        /** Every `wasi_snapshot_preview1` function. */
        val FUNCTIONS: Set<String> = setOf(
            "args_get", "args_sizes_get", "environ_get", "environ_sizes_get", "clock_res_get", "clock_time_get",
            "fd_advise", "fd_allocate", "fd_close", "fd_datasync", "fd_fdstat_get", "fd_fdstat_set_flags",
            "fd_fdstat_set_rights", "fd_filestat_get", "fd_filestat_set_size", "fd_filestat_set_times", "fd_pread",
            "fd_prestat_get", "fd_prestat_dir_name", "fd_pwrite", "fd_read", "fd_readdir", "fd_renumber", "fd_seek",
            "fd_sync", "fd_tell", "fd_write", "path_create_directory", "path_filestat_get", "path_filestat_set_times",
            "path_link", "path_open", "path_readlink", "path_remove_directory", "path_rename", "path_symlink",
            "path_unlink_file", "poll_oneoff", "proc_exit", "proc_raise", "sched_yield", "random_get", "sock_accept",
            "sock_recv", "sock_send", "sock_shutdown",
        )
    }
}
