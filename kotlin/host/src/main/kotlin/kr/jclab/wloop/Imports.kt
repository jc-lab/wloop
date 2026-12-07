// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package kr.jclab.wloop

import kotlin.reflect.typeOf

/** Host function call info. */
class HostCall internal constructor(
    val module: String,
    val name: String,
    val instance: Wloop,
)

/**
 * A Host function imported by the Guest. Arguments are decoded values (see Codec.kt).
 * Exceptions become HOST errors (a [WloopException] keeps its category; cancellation/timeout become CANCELLED/TIMEOUT).
 */
sealed interface HostFunction

/** Synchronous Host function. Runs on the loop thread, so it must not block for long; use [AsyncHostFunction] for that. */
class SyncHostFunction(val body: (HostCall, List<Any?>) -> Any?) : HostFunction

/**
 * Asynchronous Host function (PROMISE_H). Runs in the instance's coroutine scope (Dispatchers.Default);
 * the coroutine is cancelled when the Guest stops waiting for the result (cancellation/timeout).
 */
class AsyncHostFunction(val body: suspend (HostCall, List<Any?>) -> Any?) : HostFunction

/** `{ module: { function: implementation } }`. */
class Imports {
    @PublishedApi
    internal val modules: MutableMap<String, MutableMap<String, HostFunction>> = LinkedHashMap()

    /** Adds a function to a module. */
    fun module(name: String, block: ModuleImports.() -> Unit) {
        ModuleImports(modules.getOrPut(name) { LinkedHashMap() }).block()
    }

    /** A new Imports combining this with another. [other] wins on name conflicts. */
    operator fun plus(other: Imports): Imports = Imports().also { out ->
        for (src in listOf(this, other)) {
            for ((m, fns) in src.modules) out.modules.getOrPut(m) { LinkedHashMap() }.putAll(fns)
        }
    }

    internal fun lookup(module: String, name: String): HostFunction? = modules[module]?.get(name)
}

/** Functions of one import module. Typed lambdas convert arguments using the spec 2.7 rules. */
class ModuleImports @PublishedApi internal constructor(
    @PublishedApi internal val fns: MutableMap<String, HostFunction>,
) {
    /** Synchronous function that receives the decoded argument list as is. */
    fun raw(name: String, body: (HostCall, List<Any?>) -> Any?) {
        fns[name] = SyncHostFunction(body)
    }

    /** Asynchronous function that receives the decoded argument list as is. */
    fun rawAsync(name: String, body: suspend (HostCall, List<Any?>) -> Any?) {
        fns[name] = AsyncHostFunction(body)
    }

    fun function(name: String, body: () -> Any?) =
        raw(name) { c, a -> arity(c, a, 0); body() }

    inline fun <reified A> function(name: String, noinline body: (A) -> Any?) =
        raw(name) { c, a -> arity(c, a, 1); body(arg(c, a, 0, typeOf<A>()) as A) }

    inline fun <reified A, reified B> function(name: String, noinline body: (A, B) -> Any?) =
        raw(name) { c, a -> arity(c, a, 2); body(arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B) }

    inline fun <reified A, reified B, reified C> function(name: String, noinline body: (A, B, C) -> Any?) =
        raw(name) { c, a ->
            arity(c, a, 3)
            body(arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B, arg(c, a, 2, typeOf<C>()) as C)
        }

    inline fun <reified A, reified B, reified C, reified D> function(name: String, noinline body: (A, B, C, D) -> Any?) =
        raw(name) { c, a ->
            arity(c, a, 4)
            body(arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B, arg(c, a, 2, typeOf<C>()) as C, arg(c, a, 3, typeOf<D>()) as D)
        }

    inline fun <reified A, reified B, reified C, reified D, reified E> function(name: String, noinline body: (A, B, C, D, E) -> Any?) =
        raw(name) { c, a ->
            arity(c, a, 5)
            body(
                arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B, arg(c, a, 2, typeOf<C>()) as C,
                arg(c, a, 3, typeOf<D>()) as D, arg(c, a, 4, typeOf<E>()) as E,
            )
        }

    inline fun <reified A, reified B, reified C, reified D, reified E, reified F> function(
        name: String,
        noinline body: (A, B, C, D, E, F) -> Any?,
    ) = raw(name) { c, a ->
        arity(c, a, 6)
        body(
            arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B, arg(c, a, 2, typeOf<C>()) as C,
            arg(c, a, 3, typeOf<D>()) as D, arg(c, a, 4, typeOf<E>()) as E, arg(c, a, 5, typeOf<F>()) as F,
        )
    }

    fun async(name: String, body: suspend () -> Any?) =
        rawAsync(name) { c, a -> arity(c, a, 0); body() }

    inline fun <reified A> async(name: String, noinline body: suspend (A) -> Any?) =
        rawAsync(name) { c, a -> arity(c, a, 1); body(arg(c, a, 0, typeOf<A>()) as A) }

    inline fun <reified A, reified B> async(name: String, noinline body: suspend (A, B) -> Any?) =
        rawAsync(name) { c, a -> arity(c, a, 2); body(arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B) }

    inline fun <reified A, reified B, reified C> async(name: String, noinline body: suspend (A, B, C) -> Any?) =
        rawAsync(name) { c, a ->
            arity(c, a, 3)
            body(arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B, arg(c, a, 2, typeOf<C>()) as C)
        }

    inline fun <reified A, reified B, reified C, reified D> async(name: String, noinline body: suspend (A, B, C, D) -> Any?) =
        rawAsync(name) { c, a ->
            arity(c, a, 4)
            body(arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B, arg(c, a, 2, typeOf<C>()) as C, arg(c, a, 3, typeOf<D>()) as D)
        }

    inline fun <reified A, reified B, reified C, reified D, reified E> async(
        name: String,
        noinline body: suspend (A, B, C, D, E) -> Any?,
    ) = rawAsync(name) { c, a ->
        arity(c, a, 5)
        body(
            arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B, arg(c, a, 2, typeOf<C>()) as C,
            arg(c, a, 3, typeOf<D>()) as D, arg(c, a, 4, typeOf<E>()) as E,
        )
    }

    inline fun <reified A, reified B, reified C, reified D, reified E, reified F> async(
        name: String,
        noinline body: suspend (A, B, C, D, E, F) -> Any?,
    ) = rawAsync(name) { c, a ->
        arity(c, a, 6)
        body(
            arg(c, a, 0, typeOf<A>()) as A, arg(c, a, 1, typeOf<B>()) as B, arg(c, a, 2, typeOf<C>()) as C,
            arg(c, a, 3, typeOf<D>()) as D, arg(c, a, 4, typeOf<E>()) as E, arg(c, a, 5, typeOf<F>()) as F,
        )
    }

    @PublishedApi
    internal fun arity(call: HostCall, args: List<Any?>, n: Int) {
        if (args.size != n) {
            throw WloopException.invalidArgument("${call.module}.${call.name} takes $n argument(s), got ${args.size}")
        }
    }

    @PublishedApi
    internal fun arg(call: HostCall, args: List<Any?>, i: Int, type: kotlin.reflect.KType): Any? = try {
        Convert.to(args[i], type)
    } catch (e: WloopException) {
        if (e.category != Category.INVALID_ARGUMENT) throw e
        throw WloopException.invalidArgument("${call.module}.${call.name} argument $i: ${e.message}")
    }
}

/** Builds an [Imports]. */
fun imports(block: Imports.() -> Unit): Imports = Imports().apply(block)
