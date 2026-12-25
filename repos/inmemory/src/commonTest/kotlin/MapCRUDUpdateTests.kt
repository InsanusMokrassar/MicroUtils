package full

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.MapsReposDefaultMutableSharedFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

/** Checks subclass validation and notifications for writes completed before a batch fails. */
class MapCRUDUpdateTests {
    /** Adds non-negative increments and delegates invalid inputs to [reject] for both overloads. */
    private fun repository(
        locker: SmartRWLocker = SmartRWLocker(),
        updates: MutableSharedFlow<Int> = MapsReposDefaultMutableSharedFlow(),
        reject: suspend () -> Nothing
    ) = object : MapCRUDRepo<Int, Int, Int>(
        map = mutableMapOf(
            1 to 10,
            2 to 20
        ),
        locker = locker
    ) {
        /** Allows tests to exercise both buffered and suspending notification delivery. */
        override val _updatedObjectsFlow = updates

        /** Uses the input as both ID and initial counter. */
        override suspend fun createObject(newValue: Int) = newValue to newValue

        /** Performs the same validation on each increment, including repeated IDs. */
        override suspend fun updateObject(
            newValue: Int,
            id: Int,
            old: Int
        ): Int {
            if (newValue < 0) reject()
            return old + newValue
        }
    }

    /** A rejected increment leaves one notification per changed ID in first-update order. */
    @Test
    fun bothOverloadsValidateAndReportOnlyStoredChangesAfterUnlock() = runTest {
        val failure = IllegalArgumentException("Negative increment")
        val locker = SmartRWLocker()
        val repo = repository(
            locker = locker,
            updates = MutableSharedFlow()
        ) {
            throw failure
        }
        val events = mutableListOf<Int>()
        backgroundScope.launch(context = Dispatchers.Unconfined) {
            repo.updatedObjectsFlow.collect {
                assertFalse(actual = locker.writeMutex.isLocked)
                events.add(element = it)
            }
        }

        val singleFailure = assertFailsWith<IllegalArgumentException> {
            repo.update(
                id = 1,
                value = -1
            )
        }
        val batchFailure = assertFailsWith<IllegalArgumentException> {
            repo.update(
                values = listOf(
                    3 to -1,
                    2 to 1,
                    1 to 2,
                    2 to 3,
                    1 to -1,
                    1 to 5
                )
            )
        }

        assertSame(
            expected = failure,
            actual = singleFailure
        )
        assertSame(
            expected = failure,
            actual = batchFailure
        )
        assertEquals(
            expected = mapOf(
                1 to 12,
                2 to 24
            ),
            actual = repo.getAll()
        )
        assertEquals(
            expected = listOf(
                24,
                12
            ),
            actual = events
        )
    }

    /** Cancelling a suspended callback still publishes earlier replacements to the default flow. */
    @Test
    fun cancellationReportsCompletedUpdates() = runTest {
        val suspended = CompletableDeferred<Unit>()
        val repo = repository {
            suspended.complete(value = Unit)
            awaitCancellation()
        }
        val events = mutableListOf<Int>()
        backgroundScope.launch(context = Dispatchers.Unconfined) {
            repo.updatedObjectsFlow.toList(destination = events)
        }
        val writer = launch {
            assertFailsWith<CancellationException> {
                repo.update(
                    values = listOf(
                        1 to 1,
                        2 to -1
                    )
                )
            }
        }
        suspended.await()
        writer.cancelAndJoin()

        assertEquals(
            expected = listOf(element = 11),
            actual = events
        )
        assertEquals(
            expected = 11,
            actual = repo.getById(id = 1)
        )
    }

    /** A blocked collector cannot delay cancellation indefinitely or hide the original failure. */
    @Test
    fun cancelledPublicationPreservesUpdateFailure() = runTest {
        val failure = IllegalArgumentException("Negative increment")
        val repo = repository(updates = MutableSharedFlow()) {
            throw failure
        }
        val received = CompletableDeferred<Unit>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.updatedObjectsFlow.collect {
                received.complete(value = Unit)
                awaitCancellation()
            }
        }
        val writer = launch {
            val thrown = assertFailsWith<IllegalArgumentException> {
                repo.update(
                    values = listOf(
                        1 to 1,
                        2 to 1,
                        2 to -1
                    )
                )
            }
            assertSame(
                expected = failure,
                actual = thrown
            )
        }

        withTimeout(timeMillis = 1_000L) {
            received.await()
            writer.cancelAndJoin()
        }
    }
}
