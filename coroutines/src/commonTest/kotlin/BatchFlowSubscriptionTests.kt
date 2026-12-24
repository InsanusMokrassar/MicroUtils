import dev.inmo.kslog.common.KSLog
import dev.inmo.micro_utils.coroutines.batchedNotifications
import dev.inmo.micro_utils.coroutines.subscribeBatches
import dev.inmo.micro_utils.coroutines.subscribeBatchesLogging
import dev.inmo.micro_utils.coroutines.subscribeBatchesLoggingDropExceptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Check batch boundaries, subscription lifetime and handler failures on a single test dispatcher. */
@OptIn(ExperimentalCoroutinesApi::class)
class BatchFlowSubscriptionTests {
    /** Finite sources drain all pending events in their own order, including equal occurrences. */
    @Test
    fun batchedNotificationsDrainEachSource() = runTest {
        val first = listOf(
            1,
            1,
            3,
        )
        val second = listOf(
            2,
            4,
            2,
        )
        val events = batchedNotifications(
            first.asFlow(),
            second.asFlow(),
        ).toList()

        assertEquals(
            expected = first to second,
            actual = events.partition {
                it % 2 == 1
            },
        )
    }

    /** Collect messages and their causes without replacing the global logger. */
    private fun MutableList<String>.logger() = KSLog { _, _, message, cause ->
        add(element = "$message ${cause?.message}")
    }

    /** Subscribe immediately and drain all pending values in order once the first handler returns. */
    @Test
    fun drainsPendingBatchAfterSourceCompletion() = runTest {
        val source = MutableSharedFlow<Int?>(extraBufferCapacity = 1)
        val release = CompletableDeferred<Unit>()
        val batches = mutableListOf<List<Int?>>()
        val pending = listOf(
            2,
            null,
            2,
            3,
        )
        val job = source.take(count = pending.size + 1).subscribeBatches(scope = this) {
            batches.add(element = it)
            release.await()
        }

        assertEquals(
            expected = 1,
            actual = source.subscriptionCount.value,
        )
        assertTrue(actual = source.tryEmit(value = 1))
        runCurrent()
        pending.forEach {
            assertTrue(actual = source.tryEmit(value = it))
            runCurrent()
        }

        assertEquals(
            expected = 0,
            actual = source.subscriptionCount.value,
        )
        assertFalse(actual = job.isCompleted)
        val first = listOf<Int?>(element = 1)
        assertEquals(
            expected = listOf(element = first),
            actual = batches,
        )

        release.complete(value = Unit)
        runCurrent()
        assertTrue(actual = job.isCompleted)
        assertFalse(actual = job.isCancelled)
        assertEquals(
            expected = listOf(
                first,
                pending,
            ),
            actual = batches,
        )
    }

    /** A synchronous producer gives the consumer a turn before the entire stream is exhausted. */
    @Test
    fun synchronousFlowSharesTheDispatcher() = runTest {
        val total = 10_000
        var emitted = 0
        var consumed = 0
        var firstBatchAt = 0
        val source = flow {
            repeat(times = total) {
                emitted++
                emit(value = it)
            }
        }
        val job = source.subscribeBatches(scope = this) { batch ->
            if (consumed == 0) {
                firstBatchAt = emitted
            }
            for (item in batch) {
                assertEquals(
                    expected = consumed++,
                    actual = item,
                )
            }
        }
        assertEquals(
            expected = 0,
            actual = consumed,
        )
        job.join()

        assertTrue(actual = firstBatchAt in 1 until total)
        assertEquals(
            expected = total,
            actual = consumed,
        )
    }

    /** Source cancellation interrupts a busy handler and leaves other subscriptions usable. */
    @Test
    fun sourceCancellationStopsOnlyItsSubscription() = runTest {
        val siblingSource = MutableSharedFlow<Int>()
        val siblingValues = mutableListOf<Int>()
        val sibling = siblingSource.subscribeBatches(scope = backgroundScope) {
            siblingValues.addAll(elements = it)
        }

        val started = CompletableDeferred<Unit>()
        val cancellation = CancellationException("source cancelled")
        val batches = mutableListOf<List<Int>>()
        val job = flow {
            emit(value = 1)
            started.await()
            emit(value = 2)
            throw cancellation
        }.subscribeBatches(scope = backgroundScope) {
            batches.add(element = it)
            started.complete(value = Unit)
            awaitCancellation()
        }
        var cause: Throwable? = null
        job.invokeOnCompletion {
            cause = it
        }

        runCurrent()
        assertTrue(actual = job.isCompleted)
        assertTrue(actual = job.isCancelled)
        assertSame(
            expected = cancellation,
            actual = cause,
        )
        assertEquals(
            expected = listOf(element = listOf(element = 1)),
            actual = batches,
        )

        siblingSource.emit(value = 3)
        runCurrent()
        assertEquals(
            expected = listOf(element = 3),
            actual = siblingValues,
        )
        sibling.cancelAndJoin()
    }

    /** Cancelling the collector job before returning normally still discards its queued batch. */
    @Test
    fun collectorJobCancellationDiscardsPendingBatch() = runTest {
        val batches = mutableListOf<List<Int>>()
        val job = flow {
            emit(value = 1)
            currentCoroutineContext().job.cancel()
        }.subscribeBatches(scope = this) {
            batches.add(element = it)
        }

        runCurrent()
        assertTrue(actual = job.isCompleted)
        assertTrue(actual = job.isCancelled)
        assertTrue(actual = batches.isEmpty())
    }

    /** A failing source interrupts the handler and propagates the failure to the parent. */
    @Test
    fun propagatesSourceFailure() = runTest {
        val started = CompletableDeferred<Unit>()
        val failure = assertFailsWith<IllegalStateException> {
            coroutineScope {
                flow {
                    emit(value = 1)
                    started.await()
                    error(message = "source failed")
                }.subscribeBatches(scope = this) {
                    started.complete(value = Unit)
                    awaitCancellation()
                }
            }
        }
        assertEquals(
            expected = "source failed",
            actual = failure.message,
        )
    }

    /** An unhandled batch failure reaches the subscription's parent. */
    @Test
    fun propagatesHandlerFailure() = runTest {
        val failure = assertFailsWith<IllegalStateException> {
            coroutineScope {
                flowOf(value = 1).subscribeBatches(scope = this) {
                    error(message = "failed")
                }
            }
        }
        assertEquals(
            expected = "failed",
            actual = failure.message,
        )
    }

    /** Logging reports a failing batch once and preserves the failure for the caller. */
    @Test
    fun logsAndPropagatesHandlerFailure() = runTest {
        val messages = mutableListOf<String>()
        val failure = assertFailsWith<IllegalStateException> {
            coroutineScope {
                flowOf(value = 7).subscribeBatchesLogging(
                    scope = this,
                    errorMessageBuilder = {
                        "item $this"
                    },
                    logger = messages.logger(),
                ) {
                    error(message = "failed")
                }
            }
        }
        assertEquals(
            expected = "failed",
            actual = failure.message,
        )
        assertEquals(
            expected = listOf(element = "item 7 failed"),
            actual = messages,
        )
    }

    /** Drop one failed batch, then cancel the next suspended handler without logging cancellation. */
    @Test
    fun logsFirstElementAndContinuesUntilCancelled() = runTest {
        val source = MutableSharedFlow<Int>()
        val messages = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val batches = mutableListOf<List<Int>>()
        var stopped = false
        val job = source.subscribeBatchesLoggingDropExceptions(
            scope = this,
            errorMessageBuilder = {
                "item $this"
            },
            logger = messages.logger(),
        ) {
            batches.add(element = it)
            when (it.first()) {
                1 -> release.await()
                2 -> error(message = "failed")
                else -> try {
                    awaitCancellation()
                } finally {
                    stopped = true
                }
            }
        }

        source.emit(value = 1)
        runCurrent()
        source.emit(value = 2)
        source.emit(value = 3)
        release.complete(value = Unit)
        runCurrent()
        source.emit(value = 4)
        runCurrent()
        source.emit(value = 5)
        job.cancelAndJoin()

        assertTrue(actual = stopped)
        assertEquals(
            expected = 0,
            actual = source.subscriptionCount.value,
        )
        assertEquals(
            expected = listOf(
                listOf(element = 1),
                listOf(
                    2,
                    3,
                ),
                listOf(element = 4),
            ),
            actual = batches,
        )
        assertEquals(
            expected = listOf(element = "item 2 failed"),
            actual = messages,
        )
    }
}
