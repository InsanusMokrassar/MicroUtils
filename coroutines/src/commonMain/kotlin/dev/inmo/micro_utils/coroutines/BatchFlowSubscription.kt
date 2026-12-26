@file:Suppress("NOTHING_TO_INLINE")

package dev.inmo.micro_utils.coroutines

import dev.inmo.kslog.common.KSLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield

/**
 * Start collecting immediately and call [block] sequentially with all values pending at each
 * handoff. Each nonempty list keeps emission order, duplicates and nulls. While [block] runs,
 * the collector accumulates the next list without a size limit or a timer.
 *
 * @param scope Owns the collector and the consumer.
 * @param block Receives a separate list that the collector will never modify again.
 * @return A job that drains the last batch on normal completion. Cancelling the source or
 * this job cancels the active [block] and discards pending data without cancelling [scope].
 * An unhandled failure ends the subscription.
 */
inline fun <T> Flow<T>.subscribeBatches(
    scope: CoroutineScope,
    noinline block: suspend (List<T>) -> Unit,
) = scope.launch(start = CoroutineStart.UNDISPATCHED) {
    ensureActive()
    val subscription = coroutineContext.job
    val mutex = Mutex()
    var pending = mutableListOf<T>()
    val ready = Channel<Unit>(capacity = Channel.CONFLATED)

    launch(start = CoroutineStart.UNDISPATCHED) {
        var received = 0
        this@subscribeBatches.collect { value ->
            mutex.withLock {
                pending.add(element = value)
                if (pending.size == 1) {
                    ready.trySend(element = Unit)
                }
            }

            // A synchronous source can otherwise monopolize a single dispatcher indefinitely.
            // Yielding gives the consumer a turn without imposing a limit on its next batch.
            if (++received % 1024 == 0) {
                yield()
            }
        }
    }.invokeOnCompletion { cause ->
        if (cause is CancellationException) {
            subscription.cancel(cause = cause)
        }
        ready.close(cause = cause)
    }

    // Attach immediately, but let the scope dispatch handlers even for synchronous emissions.
    yield()
    for (signal in ready) {
        val batch = mutex.withLock {
            val accumulated = pending
            pending = mutableListOf()
            accumulated
        }
        ensureActive()
        block(batch)
    }
}

/**
 * Subscribe as in [subscribeBatches]. If [block] fails, log once through [logger] and
 * rethrow. The first item in the failed batch is the receiver of [errorMessageBuilder].
 * Cancellation propagates without logging.
 */
inline fun <T> Flow<T>.subscribeBatchesLogging(
    scope: CoroutineScope,
    noinline errorMessageBuilder: T.(Throwable) -> Any = {
        "Something web wrong"
    },
    logger: KSLog = KSLog,
    noinline block: suspend (List<T>) -> Unit
) = subscribeBatches(scope = scope) { batch ->
    batch.first().runCatchingLogging(
        errorMessageBuilder = errorMessageBuilder,
        logger = logger,
    ) {
        block(batch)
    }.getOrThrow()
}

/**
 * Subscribe as in [subscribeBatches]. Log a failed [block] once through [logger] and continue
 * with the next batch. The first item is the receiver of [errorMessageBuilder]. Cancellation
 * and upstream failures still terminate the subscription.
 */
inline fun <T> Flow<T>.subscribeBatchesLoggingDropExceptions(
    scope: CoroutineScope,
    noinline errorMessageBuilder: T.(Throwable) -> Any = {
        "Something web wrong"
    },
    logger: KSLog = KSLog,
    noinline block: suspend (List<T>) -> Unit
) = subscribeBatches(scope = scope) { batch ->
    batch.first().runCatchingLogging(
        errorMessageBuilder = errorMessageBuilder,
        logger = logger,
    ) {
        block(batch)
    }
}
