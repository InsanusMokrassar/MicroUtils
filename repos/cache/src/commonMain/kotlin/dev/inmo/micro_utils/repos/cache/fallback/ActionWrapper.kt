package dev.inmo.micro_utils.repos.cache.fallback

import dev.inmo.micro_utils.coroutines.runCatchingSafely
import kotlinx.coroutines.withTimeout

/**
 * Defines how a fallback cache calls its source, for example directly or with a timeout.
 * Implementations must distinguish a failed call from a successful empty or null result.
 */
interface ActionWrapper {
    /**
     * Run [block] according to this wrapper's policy and report source errors as a failed [Result].
     *
     * @return The source result, including a successful null, or a failure that allows a cache lookup.
     */
    suspend fun <T> wrap(block: suspend () -> T): Result<T>

    /**
     * Runs source reads with [withTimeout] inside [runCatchingSafely].
     *
     * @param timeoutMillis Time allowed for each call in milliseconds. A non-positive value times out immediately.
     */
    class Timeouted(private val timeoutMillis: Long) : ActionWrapper {
        /** Return a failure when [block] times out or throws, allowing the caller to consult its fallback. */
        override suspend fun <T> wrap(block: suspend () -> T): Result<T> = runCatchingSafely {
            withTimeout(timeoutMillis) {
                block()
            }
        }
    }
    /** Invokes each source read once without imposing a timeout. */
    object Direct : ActionWrapper {

        /** Use [runCatchingSafely] to preserve successful results and capture source exceptions. */
        override suspend fun <T> wrap(block: suspend () -> T): Result<T> = runCatchingSafely { block() }
    }
}
