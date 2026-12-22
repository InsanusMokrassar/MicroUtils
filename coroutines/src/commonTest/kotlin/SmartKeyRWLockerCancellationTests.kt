import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withReadAcquires
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.coroutines.withWriteLocks
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** Checks cancellation while a concurrent operation holds the key map mutex. */
class SmartKeyRWLockerCancellationTests {
    /** Two keys can be held while a third key triggers cancellation. */
    private val locker = SmartKeyRWLocker<Any>(
        globalLockerReadPermits = 3,
        perKeyReadPermits = 1,
    )

    /** Distinct keys require independent releases in the multi-key extensions. */
    private val keys = listOf(
        "first",
        "second",
    )

    /** A cancelled reader must return both the key permit and the global permit. */
    @Test
    fun cancelledKeyReaderReleasesPermits() = checkOwnerCancellation(keys = listOf(element = "first")) {
        locker.withReadAcquire(key = "first") {
            awaitCancellation()
        }
    }

    /** A cancelled writer must unlock the key and return the global permit. */
    @Test
    fun cancelledKeyWriterUnlocksKey() = checkOwnerCancellation(keys = listOf(element = "first")) {
        locker.withWriteLock(key = "first") {
            awaitCancellation()
        }
    }

    /** Cancellation during the first release must leave no acquired read permits. */
    @Test
    fun cancelledMultiKeyReaderReleasesEveryKey() = checkOwnerCancellation(keys = keys) {
        locker.withReadAcquires(keys = keys) {
            awaitCancellation()
        }
    }

    /** Cancellation during the first unlock must leave no locked keys. */
    @Test
    fun cancelledMultiKeyWriterUnlocksEveryKey() = checkOwnerCancellation(keys = keys) {
        locker.withWriteLocks(keys = keys) {
            awaitCancellation()
        }
    }

    /** A reader cancelled before entering the action must return the global permit taken before lookup. */
    @Test
    fun readerCancelledDuringKeyLookupReturnsGlobalPermit() = runTest {
        lateinit var reader: Job
        duringKeyLookup {
            reader = launch(start = CoroutineStart.UNDISPATCHED) {
                locker.withReadAcquire(key = "first") {
                    fail(message = "The key lookup must still be pending")
                }
            }
            assertEquals(
                expected = 1,
                actual = locker.readSemaphore().freePermits,
            )
            reader.cancel()
        }

        reader.join()
        assertTrue(actual = reader.isCancelled)
        assertEquals(
            expected = locker.readSemaphore().maxPermits,
            actual = locker.readSemaphore().freePermits,
        )
    }

    /** Run [hold] unconfined so cancellation starts cleanup before the competing lookup returns. */
    private fun checkOwnerCancellation(
        keys: List<String>,
        hold: suspend () -> Unit,
    ) = runTest {
        val owner = launch(context = Dispatchers.Unconfined) {
            hold()
        }
        for (key in keys) {
            assertEquals(
                expected = 0,
                actual = locker.readSemaphoreOrNull(key = key)?.freePermits,
                message = "Expected the owner to hold $key before cancellation",
            )
        }

        duringKeyLookup {
            owner.cancel()
        }
        owner.join()
        assertTrue(actual = owner.isCancelled)

        for (key in keys) {
            assertFalse(
                actual = locker.isWriteLocked(key = key),
                message = "Write lock retained for $key",
            )
            assertEquals(
                expected = 1,
                actual = locker.readSemaphoreOrNull(key = key)?.freePermits,
                message = "Read permit retained for $key",
            )
        }
        assertEquals(
            expected = locker.readSemaphore().maxPermits,
            actual = locker.readSemaphore().freePermits,
        )
    }

    /** Invoke [action] once inside the map lookup, even if insertion and release hash the key again. */
    private suspend fun duringKeyLookup(action: () -> Unit) {
        var triggered = false
        val otherKey = object {
            /** Keep the hash stable across lookups. */
            override fun hashCode(): Int {
                if (!triggered) {
                    triggered = true
                    action()
                }

                return 0
            }
        }

        locker.withReadAcquire(key = otherKey) {
            assertTrue(actual = triggered)
        }
    }
}
