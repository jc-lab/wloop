// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package kr.jclab.wloop

import kotlinx.coroutines.TimeoutCancellationException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

/** ERROR TV category (spec/ABI.md 2.5). */
enum class Category(val id: Int) {
    GUEST(0),
    HOST(1),
    INVALID_ARGUMENT(2),
    CANCELLED(3),
    TIMEOUT(4),
    OOM(5),
    TRAP(6),
    DEADLOCK(7),
    NOT_FOUND(8),
    UNKNOWN(-1),
    ;

    companion object {
        fun of(id: Int): Category = entries.firstOrNull { it.id == id } ?: UNKNOWN
    }
}

/**
 * An error that crosses the boundary. Maps 1:1 to an ERROR TV.
 * If [wireMessage] and [detail] are null, it is sent as an inline ERROR that uses no memory.
 */
class WloopException(
    val category: Category,
    val code: Int = 0,
    val wireMessage: String? = null,
    cause: Throwable? = null,
    /** Original value when the category is UNKNOWN. */
    val categoryId: Int = category.id,
    /**
     * Structured detail (ErrorRecord.detail), decoded like any other value (a STRUCT is a [WStruct]).
     * Set it when throwing from a Host function to send it to the Guest.
     */
    val detail: Any? = null,
) : RuntimeException(wireMessage ?: "${category.name}($code)", cause) {
    override fun toString(): String = "WloopException(${category.name}, code=$code): $message"

    companion object {
        fun invalidArgument(message: String) = WloopException(Category.INVALID_ARGUMENT, 0, message)
        fun notFound(message: String) = WloopException(Category.NOT_FOUND, 0, message)
        fun oom(message: String) = WloopException(Category.OOM, 0, message)
        fun trap(message: String, cause: Throwable? = null) = WloopException(Category.TRAP, 0, message, cause)

        /** Converts an arbitrary exception into an error to send to the Guest. Cancellation/timeout become CANCELLED/TIMEOUT. */
        fun fromHost(e: Throwable): WloopException = when (e) {
            is WloopException -> e
            is TimeoutCancellationException, is TimeoutException ->
                WloopException(Category.TIMEOUT, 0, e.message ?: "timed out", e)
            is CancellationException, is kotlinx.coroutines.CancellationException ->
                WloopException(Category.CANCELLED, 0, e.message ?: "cancelled", e)
            else -> WloopException(Category.HOST, 0, e.message ?: e.javaClass.name, e)
        }
    }
}
