import dev.inmo.kslog.common.KSLog
import dev.inmo.micro_utils.coroutines.subscribeBatches
import dev.inmo.micro_utils.coroutines.subscribeBatchesLogging
import dev.inmo.micro_utils.coroutines.subscribeBatchesLoggingDropExceptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Check batch boundaries, subscription lifetime and handler failures on a single test dispatcher. */
@OptIn(ExperimentalCoroutinesApi::class)
class BatchFlowSubscriptionTests {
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
