// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

// wloop instance: loading, import wiring, export calls, async loop (spec/ABI.md chapter 4, chapters 6–10).
package kr.jclab.wloop

import kr.jclab.wloop.spi.ProcExitException
import kr.jclab.wloop.spi.WasiSetup
import kr.jclab.wloop.spi.WasmExternKind
import kr.jclab.wloop.spi.WasmFunction
import kr.jclab.wloop.spi.WasmImport
import kr.jclab.wloop.spi.WasmInstanceHandle
import kr.jclab.wloop.spi.WasmModuleHandle
import kr.jclab.wloop.spi.WasmRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Guest log level. */
enum class LogLevel { TRACE, DEBUG, INFO, WARN, ERROR }

/** Module settings. Apply to every instance of the module. */
class WloopConfig {
    /** Maximum number of pages an instance may use (default 16384 = 1 GiB). */
    var maxPages: Int = 16384

    /** Maximum number of tasks to run per `wloop_poll`. */
    var pollBudget: Int = 64

    /** Whether to fail calls that can never finish with DEADLOCK (spec 6.4). Turn off if an export is designed to be woken only by another export call. */
    var detectDeadlock: Boolean = true

    /**
     * The wasm engine. null picks one from the classpath: the runtime named by the `wloop.runtime` system property
     * ("wasmtime", "chicory"), else the available one with the highest priority (wloop-host-wasmtime where its native
     * library supports the platform, then wloop-host-chicory).
     */
    var runtime: WasmRuntime? = null

    /** Guest log handler. */
    var log: (LogLevel, String) -> Unit = { level, msg -> System.err.println("[wloop:${level.name.lowercase()}] $msg") }

    /** User imports. */
    var imports: Imports = Imports()

    /**
     * Imports supplied as they are, outside the TV ABI: plain wasm values and access to the guest's memory. Use them
     * for imports a guest's C code declares itself, e.g. rquickjs' `env.__rquickjs_host_now_us() -> f64` on
     * wasm32-unknown-unknown.
     *
     * A module named here is supplied entirely by [rawImports] and replaces any module of the same name in
     * [imports]; supplying `wasi_snapshot_preview1` here implements WASI yourself (leave [wasi] null then). The
     * runtime module `wloop` cannot be replaced. Signatures are checked when the guest is instantiated.
     */
    var rawImports: List<RawHostFunction> = emptyList()

    /**
     * Turns on the built-in WASI preview 1 for guests that import `wasi_snapshot_preview1` (wasm32-wasip1). null
     * leaves it off, and such a guest then fails with NOT_FOUND. See [WasiConfig] and [wasi].
     */
    var wasi: WasiConfig? = null

    /** Turns on WASI with the settings in [block] (`wasi { }` for the defaults). */
    fun wasi(block: WasiConfig.() -> Unit = {}) {
        wasi = WasiConfig().apply(block)
    }

    /**
     * Adds the imports declared in [block] to [imports] and returns the merged result.
     *
     * Inside `Wloop.create { }` this member shadows the top-level `imports { }` builder, so it returns
     * [Imports] to keep `imports = imports { ... } + httpImports { ... }` working.
     */
    fun imports(block: Imports.() -> Unit): Imports {
        imports = imports + Imports().apply(block)
        return imports
    }
}

/** Number of in-flight async operations. */
data class Pending(val guestPromises: Int, val hostOps: Int)

private val CORE_IMPORTS = setOf("page_alloc", "page_free", "log", "abort", "promise_settled", "cancel", "timer", "now")
private val CORE_EXPORTS = listOf(
    "wloop_abi_version", "wloop_init", "wloop_alloc", "wloop_free", "wloop_free_tv",
    "wloop_poll", "wloop_resolve", "wloop_resolve_batch", "wloop_cancel", "wloop_promise_release",
)

/**
 * A compiled guest module. Can create multiple instances.
 *
 * [close] releases the compiled code once it is no longer needed for new instances (running instances keep theirs);
 * with a native runtime this frees native memory sooner than garbage collection would.
 */
class WloopModule(wasm: ByteArray, val config: WloopConfig = WloopConfig()) : AutoCloseable {
    /** The engine running this module's instances. */
    val runtime: WasmRuntime = Runtimes.select(config.runtime)

    internal val handle: WasmModuleHandle = try {
        runtime.compile(wasm)
    } catch (e: WloopException) {
        throw e
    } catch (e: Exception) {
        throw WloopException(Category.INVALID_ARGUMENT, 0, "invalid wasm module: ${e.message}", e)
    }
    internal val imports: List<WasmImport> get() = handle.imports
    internal val rawImports: Map<String, Map<String, RawHostFunction>> =
        config.rawImports.groupBy { it.module }.mapValues { (_, fs) -> fs.associateBy { it.name } }
    internal val usesWasi: Boolean
    internal val hasInitialize: Boolean
    private val exports = LinkedHashMap<String, Int>()

    init {
        try {
            usesWasi = check()
            hasInitialize = handle.exports.any { it.name == "_initialize" && it.kind == WasmExternKind.FUNCTION }
        } catch (e: Throwable) {
            handle.close()
            throw e
        }
    }

    /** Validates exports and imports. Returns whether the guest imports WASI. */
    private fun check(): Boolean {
        val names = HashSet<String>()
        var hasMemory = false
        for (e in handle.exports) {
            when (e.kind) {
                WasmExternKind.MEMORY -> if (e.name == "memory") hasMemory = true
                WasmExternKind.FUNCTION -> {
                    names += e.name
                    val ft = e.type // null: a value type wloop cannot express (v128, references)
                    if (ft != null && !e.name.startsWith("wloop_") && allI64(ft)) exports[e.name] = ft.params.size
                }
                else -> {}
            }
        }
        val missingExports = CORE_EXPORTS.filter { it !in names }
        if (missingExports.isNotEmpty()) {
            throw WloopException.notFound("guest does not export ${missingExports.joinToString()} (is it built with the wloop crate?)")
        }
        if (!hasMemory) throw WloopException.notFound("guest does not export \"memory\"")
        if ("_start" in names) {
            throw WloopException.invalidArgument("guest exports _start: WASI command modules are not supported, build a reactor (crate-type cdylib)")
        }
        if ("wloop" in rawImports) throw WloopException.invalidArgument("rawImports cannot replace the runtime module \"wloop\"")
        config.wasi?.let { w ->
            if (WASI_MODULE in rawImports) throw WloopException.invalidArgument("set either wasi or rawImports for $WASI_MODULE, not both")
            w.validate()
        }

        val missing = ArrayList<String>()
        var wasi = false
        for (imp in handle.imports) {
            val (mod, name, ft) = Triple(imp.module, imp.name, imp.type)
            val raw = rawImports[mod]
            if (ft == null) {
                missing += "$mod.$name (not a function, or a value type other than i32/i64/f32/f64)"
            } else if (raw != null) {
                if (name !in raw) missing += "$mod.$name (rawImports)"
            } else if (mod == WASI_MODULE) {
                if (config.wasi == null) {
                    if (!wasi) missing += "$mod.* (WASI is off: set wasi)"
                } else if (name !in runtime.wasiFunctions) {
                    missing += "$mod.$name (not in WASI preview 1)"
                }
                wasi = true
            } else if (mod == "wloop") {
                if (name !in CORE_IMPORTS) missing += "wloop.$name (unsupported runtime import; newer ABI?)"
            } else if (config.imports.lookup(mod, name) == null) {
                missing += "$mod.$name"
            } else if (!allI64(ft)) {
                throw WloopException.invalidArgument("import $mod.$name must take and return i64 values")
            }
        }
        if (missing.isNotEmpty()) throw WloopException.notFound("missing imports: ${missing.sorted().joinToString()}")
        if (wasi) runtime.checkWasi(config.wasi!!)
        return wasi
    }

    /** List of user export names. */
    val exportNames: List<String> get() = exports.keys.sorted()

    /** Argument count of an export. */
    fun arity(name: String): Int? = exports[name]

    /** Creates a new instance. */
    fun instantiate(): Wloop = Wloop(this)

    override fun close() = handle.close()

    private fun allI64(ft: WasmFuncType) = ft.results == listOf(WasmValType.I64) && ft.params.all { it == WasmValType.I64 }
}

/**
 * A single guest instance.
 *
 * Guest code runs only on the instance's single loop thread (spec chapter 9). Public methods are safe to call from any thread
 * or coroutine, and requests are forwarded to the loop. Concurrent [call]s let async exports progress together inside the Guest.
 */
class Wloop internal constructor(val module: WloopModule) : AutoCloseable {
    companion object {
        private val ids = AtomicInteger()

        /** Compile + instantiate. */
        fun create(wasm: ByteArray, configure: WloopConfig.() -> Unit = {}): Wloop =
            WloopModule(wasm, WloopConfig().apply(configure)).instantiate()

        internal fun closedError() = WloopException(Category.CANCELLED, 0, "wloop: instance is closed")
    }

    private val config = module.config
    private val id = ids.incrementAndGet()
    private val start = System.nanoTime()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("wloop-$id"))
    private val queue = EventQueue()
    private val stdout = LogLineStream(LogLevel.INFO, config.log)
    private val stderr = LogLineStream(LogLevel.WARN, config.log)

    // Set up on the loop thread before the constructor returns (see init).
    private lateinit var instance: WasmInstanceHandle
    private lateinit var memory: WasmMemory
    private lateinit var mem: GuestMemory
    private lateinit var pages: PageManager
    private val core = HashMap<String, WasmFunction>()
    private val exports = HashMap<String, WasmFunction>()

    private val loopThread: Thread
    @Volatile private var inGuest = false
    private val done = CompletableFuture<Unit>()

    // ---- Below: loop thread only ----
    private var depth = 0
    private var poisoned: WloopException? = null
    private var closed = false
    private var abortMessage: String? = null
    /** Guest promises whose results the Host is waiting for. */
    private val guestPending = HashMap<Long, Waiter>()
    /** Host operations the Guest is waiting on → cancel function. */
    private val hostOps = HashMap<Long, () -> Unit>()
    /** Host operations that finished but are not yet delivered to the Guest. */
    private var completions = ArrayList<Completion>()
    /** Guest promises reported via promise_settled during poll. */
    private val settled = ArrayDeque<Long>()
    /** Guest promises to wloop_cancel on the next pump. */
    private val cancels = ArrayDeque<Long>()
    private var nextHostId = 1
    private var needPoll = false

    private class Completion(val promise: Long, val result: Result<Any?>)

    /** Result slot for a single call. */
    private class Waiter(val onDone: (Any?, Throwable?) -> Unit) {
        var promise = 0L
        var finished = false

        fun finish(v: Any?, e: Throwable?) {
            if (finished) return
            finished = true
            onDone(v, e)
        }
    }

    init {
        // All guest code, initialization included, runs on the loop thread (a native runtime needs its stack size).
        val ready = CompletableFuture<Unit>()
        val t = Thread(null, { run(ready) }, "wloop-loop-$id", module.runtime.loopThreadStackSize)
        t.isDaemon = true
        loopThread = t
        t.start()
        try {
            ready.join()
        } catch (e: CompletionException) {
            scope.cancel()
            throw e.cause ?: e
        }
    }

    private fun run(ready: CompletableFuture<Unit>) {
        try {
            setUp()
        } catch (e: Throwable) {
            if (::instance.isInitialized) runCatching { instance.close() }
            done.complete(Unit)
            ready.completeExceptionally(e)
            return
        }
        ready.complete(Unit)
        loop()
    }

    private fun setUp() {
        val handlers = ArrayList<WasmHostFunction?>()
        for (imp in module.imports) {
            val (mod, name, ft) = Triple(imp.module, imp.name, imp.type!!)
            val raw = module.rawImports[mod]
            handlers += when {
                raw != null -> {
                    val f = raw.getValue(name)
                    if (f.type != ft) throw WloopException.trap("instantiate: import $mod.$name has type ${f.type} in rawImports, the guest expects $ft")
                    f.body
                }
                mod == WASI_MODULE -> null
                mod == "wloop" -> WasmHostFunction { _, args -> coreImport(name, args) }
                else -> {
                    val impl = config.imports.lookup(mod, name)!!
                    WasmHostFunction { _, args -> longArrayOf(callImport(mod, name, impl, args)) }
                }
            }
        }
        val wasi = if (module.usesWasi) WasiSetup(config.wasi!!, stdout, stderr) else null
        instance = try {
            module.handle.instantiate(handlers, wasi)
        } catch (e: WloopException) {
            throw e
        } catch (e: Throwable) {
            throw WloopException.trap("instantiate: ${e.message}", e)
        }
        memory = instance.memory
        for (n in CORE_EXPORTS) core[n] = instance.function(n)!!
        for (n in module.exportNames) exports[n] = instance.function(n)!!
        mem = object : GuestMemory {
            override val memory: WasmMemory get() = this@Wloop.memory
            override fun alloc(size: Int, align: Int): Int = this@Wloop.alloc(size, align)
            override fun free(ptr: Int, size: Int, align: Int) {
                guestCall("wloop_free", ptr.toLong() and 0xffffffffL, size.toLong(), align.toLong())
            }
            override fun freeTv(tv: Tv) {
                guestCall("wloop_free_tv", tv.raw)
            }
        }
        pages = try {
            PageManager(object : GrowableMemory {
                override fun pages() = memory.pages()
                override fun grow(delta: Int) = memory.grow(delta) >= 0
            }, config.maxPages)
        } catch (e: IllegalArgumentException) {
            throw WloopException.invalidArgument(e.message ?: "invalid maxPages")
        }

        // Reactor initialization (spec 4.1): static constructors, e.g. wasi-libc's, run before anything else.
        if (module.hasInitialize) guestCall(instance.function("_initialize")!!)
        val abi = guestCall("wloop_abi_version").toInt()
        if (abi != ABI_VERSION) throw WloopException.notFound("guest ABI version $abi is not supported (host: $ABI_VERSION)")
        takeResult(Tv(guestCall("wloop_init")))
    }

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    /**
     * Calls an export and waits for the result. Works for both sync and async exports.
     * Throws [WloopException] if the Guest returns ERROR. If the calling coroutine is cancelled, cancels the Guest task
     * with `wloop_cancel`, cancels the Host operations that task was waiting on, then rethrows [CancellationException].
     */
    suspend fun call(name: String, vararg args: Any?): Any? {
        currentCoroutineContext().ensureActive()
        checkReentrant(name)
        val d = CompletableDeferred<Any?>()
        val w = Waiter { v, e -> if (e != null) d.completeExceptionally(e) else d.complete(v) }
        val argList = args.toList()
        if (!queue.push { startCall(w, name, argList) }) throw closedError()
        try {
            return d.await()
        } catch (e: CancellationException) {
            if (!d.isCompleted) queue.push { abandon(w, e) }
            throw e
        }
    }

    /** [call], then converts the result to T. */
    suspend inline fun <reified T> callAs(name: String, vararg args: Any?): T = convertTo(call(name, *args))

    /** Blocks the current thread until the result is ready. Cannot be used inside a Host function (reentrancy). */
    fun callBlocking(name: String, vararg args: Any?): Any? = runBlocking { call(name, *args) }

    /** For Java. Cancelling the future cancels the Guest task. */
    fun callAsync(name: String, vararg args: Any?): CompletableFuture<Any?> {
        val f = CompletableFuture<Any?>()
        try {
            checkReentrant(name)
        } catch (e: WloopException) {
            f.completeExceptionally(e)
            return f
        }
        val w = Waiter { v, e -> if (e != null) f.completeExceptionally(e) else f.complete(v) }
        val argList = args.toList()
        if (!queue.push { startCall(w, name, argList) }) {
            f.completeExceptionally(closedError())
            return f
        }
        f.whenComplete { _, e ->
            if (e is java.util.concurrent.CancellationException) queue.push { abandon(w, WloopException(Category.CANCELLED, 0, "cancelled", e)) }
        }
        return f
    }

    /** Page manager statistics. */
    fun stats(): PageStats = onLoop { pages.stats() }

    /** The page manager's free run list. */
    fun freeRuns(): List<Run> = onLoop { pages.freeRuns() }

    /** Number of in-flight async operations. */
    fun pending(): Pending = onLoop { Pending(guestPending.size, hostOps.size) }

    /** The error, if the instance is unusable after a trap. */
    val poisonedError: WloopException? get() = onLoop { poisoned }

    /** Current wasm memory size in bytes. */
    val memorySize: Long get() = onLoop { memory.pages().toLong() * PAGE_SIZE }

    /** Fails all pending calls (CANCELLED, "instance is closed") and closes the instance. */
    override fun close() {
        if (queue.push { shutdown(closedError(), closing = true) }) {
            queue.close()
        }
        if (Thread.currentThread() !== loopThread) done.join()
        scope.cancel()
        stdout.drain()
        stderr.drain()
    }

    // -----------------------------------------------------------------------
    // Loop (spec 6.4): wakes only when there are events, and polls the Guest only when needed.
    // -----------------------------------------------------------------------

    private fun <T> onLoop(f: () -> T): T {
        if (Thread.currentThread() === loopThread) return f()
        val r = CompletableFuture<T>()
        if (!queue.push { r.complete(f()) }) {
            done.join()
            return f()
        }
        return r.join()
    }

    private fun checkReentrant(name: String) {
        if (inGuest && Thread.currentThread() === loopThread) {
            throw WloopException.invalidArgument("re-entrant call to \"$name\" while the guest is running (spec R1)")
        }
    }

    private fun loop() {
        try {
            while (true) {
                val (events, open) = queue.take(block = !needPoll)
                for (ev in events) {
                    try {
                        ev()
                    } catch (e: Throwable) {
                        // Each event handles its own exceptions. Reaching here is a bug.
                        config.log(LogLevel.ERROR, "wloop: event failed: $e")
                    }
                }
                if (!open && events.isEmpty()) return
                if (needPoll) pump()
            }
        } finally {
            // The runtime instance (native memory for some runtimes) goes with the loop: nothing runs Guest code after this.
            try {
                instance.close()
            } catch (e: Throwable) {
                config.log(LogLevel.ERROR, "wloop: closing the instance failed: $e")
            }
            done.complete(Unit)
        }
    }

    private fun usable(): WloopException? {
        poisoned?.let { return WloopException.trap("instance is poisoned (${it.message})", it) }
        if (closed) return closedError()
        return null
    }

    private fun startCall(w: Waiter, name: String, args: List<Any?>) {
        usable()?.let { return w.finish(null, it) }
        val fn = exports[name] ?: return w.finish(null, WloopException.notFound("export \"$name\" not found"))
        val arity = module.arity(name)!!
        if (args.size != arity) {
            return w.finish(null, WloopException.invalidArgument("export \"$name\" takes $arity argument(s), got ${args.size}"))
        }
        val encoded = LongArray(arity)
        for ((k, a) in args.withIndex()) {
            try {
                encoded[k] = TvCodec.encode(mem, a).raw
            } catch (e: Throwable) {
                for (j in 0 until k) runCatching { mem.freeTv(Tv(encoded[j])) }
                val err = if (e is WloopException && e.category == Category.INVALID_ARGUMENT) {
                    WloopException.invalidArgument("export \"$name\" argument $k: ${e.message}")
                } else {
                    e
                }
                return w.finish(null, err)
            }
        }
        needPoll = true // a background task may have been created
        val t = try {
            Tv(guestCall(fn, *encoded))
        } catch (e: WloopException) {
            return w.finish(null, e)
        }
        if (t.kind == Kind.PROMISE_G) {
            w.promise = t.raw
            guestPending[t.raw] = w
            return
        }
        try {
            w.finish(takeResult(t), null)
        } catch (e: WloopException) {
            w.finish(null, e)
        }
    }

    /** The caller stopped waiting. */
    private fun abandon(w: Waiter, cause: Throwable) {
        if (w.finished) return
        if (w.promise != 0L && guestPending[w.promise] === w) {
            guestPending.remove(w.promise)
            cancels.addLast(w.promise)
            needPoll = true
        }
        w.finish(null, cause)
    }

    /** Decodes and frees an OWNED TV. Throws if it is an ERROR. */
    private fun takeResult(t: Tv): Any? {
        val v = try {
            TvCodec.decode(mem, t)
        } finally {
            if (t.owned) mem.freeTv(t)
        }
        if (v is WloopException) throw v
        return v
    }

    private fun pump() {
        needPoll = false
        if (usable() != null) return
        try {
            while (cancels.isNotEmpty()) guestCall("wloop_cancel", cancels.removeFirst())
            deliverCompletions()
            val status = guestCall("wloop_poll", config.pollBudget.toLong()).toInt()
            drainSettled()
            if (status == 1 || completions.isNotEmpty() || cancels.isNotEmpty()) {
                needPoll = true // handle other events first, then poll again
                return
            }
            checkDeadlock()
        } catch (_: WloopException) {
            // guestCall has already poisoned the instance and failed all pending calls.
        }
    }

    private fun deliverCompletions() {
        if (completions.isEmpty()) return
        val batch = completions
        completions = ArrayList()
        val pairs = batch.map { c ->
            val r = c.result.fold(
                { v -> runCatching { TvCodec.encode(mem, v) }.getOrElse { TvCodec.encodeHostError(mem, it) } },
                { e -> TvCodec.encodeHostError(mem, e) },
            )
            poisoned?.let { throw it }
            c.promise to r.raw
        }
        if (pairs.size == 1) {
            guestCall("wloop_resolve", pairs[0].first, pairs[0].second)
            return
        }
        val arr = try {
            alloc(pairs.size * 16, 8)
        } catch (e: WloopException) {
            poisoned?.let { throw it }
            for ((p, r) in pairs) guestCall("wloop_resolve", p, r)
            return
        }
        for ((k, pr) in pairs.withIndex()) {
            memory.writeLong(arr + k * 16, pr.first)
            memory.writeLong(arr + k * 16 + 8, pr.second)
        }
        guestCall("wloop_resolve_batch", arr.toLong() and 0xffffffffL, pairs.size.toLong())
    }

    /** Fetches the results of Guest promises settled during poll and delivers them to callers. */
    private fun drainSettled() {
        while (settled.isNotEmpty()) {
            val p = settled.removeFirst()
            val w = guestPending.remove(p)
            if (w == null) {
                // The waiter already cancelled: discard the result and return the cell.
                guestCall("wloop_cancel", p)
                continue
            }
            val cell = Tv(p).payload
            try {
                TvCodec.checkRange(mem, cell, 16)
            } catch (e: WloopException) {
                w.finish(null, e)
                continue
            }
            val state = memory.read(cell).toInt()
            val res = Tv(memory.readLong(cell + 8))
            if (state != 1 && state != 2) {
                w.finish(null, WloopException.trap("promise settled with unexpected state $state"))
                continue
            }
            val result = runCatching { takeResult(res) }
            guestCall("wloop_promise_release", p)
            result.fold({ w.finish(it, null) }, { w.finish(null, it) })
        }
    }

    private fun checkDeadlock() {
        if (!config.detectDeadlock || guestPending.isEmpty() || hostOps.isNotEmpty()) return
        for ((p, w) in guestPending.entries.toList()) {
            guestPending.remove(p)
            guestCall("wloop_cancel", p)
            w.finish(null, WloopException(Category.DEADLOCK, 0, "guest is waiting but no host operation is pending"))
        }
    }

    /** Host operation finished → deliver it to the Guest on the next pump. */
    private fun complete(p: Long, result: Result<Any?>) {
        if (hostOps.remove(p) == null) return // the Guest already cancelled
        if (usable() != null) return
        completions += Completion(p, result)
        needPoll = true
    }

    /** Registers a new Host promise and creates a PROMISE_H TV. */
    private fun startHostOp(cancel: () -> Unit): Long {
        val id = nextHostId
        nextHostId = if (id == -1) 1 else id + 1
        val t = Tv.of(Kind.PROMISE_H, 0, 1, id).raw
        hostOps[t] = cancel
        return t
    }

    private fun startAsync(call: HostCall, args: List<Any?>, f: AsyncHostFunction): Long {
        var t = 0L
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val r = try {
                Result.success(f.body(call, args))
            } catch (e: Throwable) {
                Result.failure(e)
            }
            queue.push { complete(t, r) }
        }
        t = startHostOp { job.cancel(CancellationException("${call.module}.${call.name} cancelled by guest")) }
        job.start()
        return t
    }

    /** trap or close. Fails all pending calls and cancels Host operations. */
    private fun shutdown(err: WloopException, closing: Boolean = false) {
        if (closing) closed = true else if (poisoned == null) poisoned = err
        for (w in guestPending.values.toList()) w.finish(null, err)
        guestPending.clear()
        for (cancel in hostOps.values.toList()) cancel()
        hostOps.clear()
        completions = ArrayList()
        settled.clear()
        cancels.clear()
        needPoll = false
    }

    // -----------------------------------------------------------------------
    // Guest execution
    // -----------------------------------------------------------------------

    private fun guestCall(name: String, vararg args: Long): Long = guestCall(core[name] ?: exports[name]!!, *args)

    /** Runs Guest code. On a trap or a fatal Host-side error, marks the instance poisoned. */
    private fun guestCall(f: WasmFunction, vararg args: Long): Long {
        usable()?.let { throw it }
        depth++
        inGuest = true
        try {
            return f.call(*args)
        } catch (e: Throwable) {
            throw poison(e)
        } finally {
            depth--
            inGuest = depth > 0
        }
    }

    private fun poison(cause: Throwable): WloopException {
        poisoned?.let { return it }
        val chain = generateSequence(cause) { it.cause }
        val page = chain.filterIsInstance<PageException>().firstOrNull()
        val exit = chain.filterIsInstance<ProcExitException>().firstOrNull()
        val msg = when {
            abortMessage != null -> "guest panicked: $abortMessage"
            page != null -> "guest violated the page protocol: ${page.message}"
            exit != null -> exit.message!!
            else -> "guest trapped: ${cause.message ?: cause.javaClass.simpleName}"
        }
        val err = WloopException.trap(msg, cause)
        shutdown(err)
        return err
    }

    // -----------------------------------------------------------------------
    // import implementations (called on the loop thread while the Guest is running)
    // -----------------------------------------------------------------------

    private fun coreImport(name: String, a: LongArray): LongArray? = when (name) {
        "page_alloc" -> intArrayOf(pages.alloc(a[0].toInt(), a[1].toInt()))
        "page_free" -> {
            pages.free(a[0].toInt(), a[1].toInt())
            null
        }
        "log" -> {
            val level = a[0].toInt().coerceIn(0, 4)
            config.log(LogLevel.entries[level], borrowedString(Tv(a[1])))
            null
        }
        "abort" -> {
            abortMessage = borrowedString(Tv(a[0]))
            null
        }
        "promise_settled" -> {
            settled.addLast(a[0])
            null
        }
        "cancel" -> {
            hostOps.remove(a[0])?.invoke()
            null
        }
        "timer" -> {
            val ms = a[0] and 0xffffffffL
            var t = 0L
            val job = scope.launch(start = CoroutineStart.LAZY) {
                delay(ms)
                queue.push { complete(t, Result.success(null)) }
            }
            t = startHostOp { job.cancel() }
            job.start()
            longArrayOf(t)
        }
        "now" -> longArrayOf((System.nanoTime() - start) / 1_000_000)
        else -> throw IllegalStateException("unknown core import $name")
    }

    private fun intArrayOf(v: Int) = longArrayOf(v.toLong() and 0xffffffffL)

    /** Wraps a user Host function in the TV ABI. Arguments are borrowed TVs. */
    private fun callImport(module: String, name: String, impl: HostFunction, raw: LongArray): Long {
        try {
            val args = try {
                raw.map { TvCodec.decode(mem, Tv(it)) }
            } catch (e: Throwable) {
                return TvCodec.encodeHostError(mem, e).raw
            }
            val call = HostCall(module, name, this)
            return when (impl) {
                is AsyncHostFunction -> startAsync(call, args, impl)
                is SyncHostFunction -> {
                    val v = try {
                        impl.body(call, args)
                    } catch (e: Throwable) {
                        return TvCodec.encodeHostError(mem, e).raw
                    }
                    try {
                        TvCodec.encode(mem, v).raw
                    } catch (e: Throwable) {
                        TvCodec.encodeHostError(mem, e).raw
                    }
                }
            }
        } finally {
            // If a nested Guest call (allocation etc.) trapped, Guest execution must not continue: unwind with an exception.
            poisoned?.let { throw it }
        }
    }

    private fun borrowedString(t: Tv): String = try {
        TvCodec.decode(mem, t)?.toString() ?: ""
    } catch (_: Throwable) {
        "<undecodable message>"
    }

    private fun alloc(size: Int, align: Int): Int {
        val p = guestCall("wloop_alloc", size.toLong() and 0xffffffffL, align.toLong()).toInt()
        if (p == 0 && size != 0) throw WloopException.oom("guest allocation of ${size.toUInt()} bytes failed")
        return p
    }
}

/** Unbounded FIFO. push never blocks (so Host operations never block the loop). */
private class EventQueue {
    private val lock = ReentrantLock()
    private val nonEmpty = lock.newCondition()
    private var items = ArrayList<() -> Unit>()
    private var closed = false

    /** Visible while briefly waiting before sleeping (a hint read without the lock). */
    @Volatile private var hasItems = false

    fun push(f: () -> Unit): Boolean = lock.withLock {
        if (closed) return false
        items.add(f)
        hasItems = true
        nonEmpty.signal()
        true
    }

    fun close() = lock.withLock {
        closed = true
        nonEmpty.signal()
    }

    /** Drains all queued events. If block, waits until at least one arrives or the queue is closed. */
    fun take(block: Boolean): Pair<List<() -> Unit>, Boolean> {
        if (block && !hasItems) {
            // Spin briefly to avoid park/unpark latency (tens of µs) during back-to-back short request-response exchanges.
            val until = System.nanoTime() + SPIN_NANOS
            while (!hasItems && System.nanoTime() < until) Thread.onSpinWait()
        }
        return lock.withLock {
            while (block && items.isEmpty() && !closed) nonEmpty.await()
            val out = items
            items = ArrayList()
            hasItems = false
            out to !closed
        }
    }

    private companion object {
        const val SPIN_NANOS = 50_000L
    }
}
