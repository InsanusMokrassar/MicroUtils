package fallback

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapWriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import dev.inmo.micro_utils.repos.cache.fallback.keyvalue.AutoRecacheKeyValueRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheWriteKeyValuesRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Exercise fallback synchronization at deterministic suspension points in the source and cache. */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoRecacheConcurrencyTests {
    /** The old snapshot stays available during a load. Its replacement excludes all cache access. */
    @Test
    fun cacheReadersAndWriterShareTheSnapshotLock() = runTest {
        val loaded = CompletableDeferred<Unit>()
        val install = CompletableDeferred<Unit>()
        val data = MapKeyValueRepo(map = mutableMapOf(1 to 10))
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Hold the source read independently of the subsequent cache replacement. */
            override suspend fun getAll(): Map<Int, Int> {
                loaded.await()
                return data.getAll()
            }
        }
        val storage = MapKeyValueRepo(map = mutableMapOf(1 to 5))
        val cache = object : KeyValueRepo<Int, Int> by storage {
            /** Suspend in the otherwise transient window between clear and set. */
            override suspend fun clear() {
                storage.clear()
                install.await()
            }
        }
        val repo = AutoRecacheKeyValueRepo(
            kvRepo = source,
            scope = backgroundScope,
            kvCache = cache,
            actionWrapper = object : ActionWrapper {
                /** Route foreground queries through the fallback throughout the refresh. */
                override suspend fun <T> wrap(block: suspend () -> T): Result<T> =
                    Result.failure(exception = IllegalStateException("Offline"))
            },
            idGetter = {
                it
            },
        )
        runCurrent()
        assertEquals(
            expected = 5,
            actual = repo.get(k = 1),
        )

        loaded.complete(value = Unit)
        runCurrent()
        assertTrue(actual = storage.getAll().isEmpty())
        val lookup = async {
            repo.get(k = 1)
        }
        val scan = async {
            repo.getAll()
        }
        val write = async {
            repo.set(toSet = mapOf(pair = 2 to 20))
        }
        runCurrent()
        assertFalse(actual = lookup.isCompleted)
        assertFalse(actual = scan.isCompleted)
        assertFalse(actual = write.isCompleted)

        install.complete(value = Unit)
        assertEquals(
            expected = 10,
            actual = lookup.await(),
        )
        assertEquals(
            expected = 10,
            actual = scan.await()[1],
        )
        write.await()
        assertEquals(
            expected = data.getAll(),
            actual = storage.getAll(),
        )
    }

    /** A pending append blocks its own key, while a different stripe can commit immediately. */
    @Test
    fun writeOnlyAppendsPreserveConcurrentOccurrences() = runTest {
        val release = CompletableDeferred<Unit>()
        val storage = MapKeyValueRepo<Int, List<Int>>()
        val cache = object : KeyValueRepo<Int, List<Int>> by storage {
            /** Read before suspending so an unprotected concurrent append would use stale data. */
            override suspend fun get(k: Int): List<Int>? {
                val values = storage.get(k = k)
                if (k == 1) release.await()
                return values
            }
        }
        val source = mutableMapOf<Int, MutableList<Int>>()
        val repo = AutoRecacheWriteKeyValuesRepo(
            originalRepo = MapWriteKeyValuesRepo(map = source),
            scope = backgroundScope,
            kvCache = cache,
        )

        val first = async {
            repo.add(toAdd = mapOf(pair = 1 to listOf(element = 5)))
        }
        runCurrent()
        val second = async {
            repo.add(toAdd = mapOf(pair = 1 to listOf(element = 6)))
        }
        val independent = async {
            repo.add(toAdd = mapOf(pair = 2 to listOf(element = 7)))
        }
        runCurrent()
        assertFalse(actual = first.isCompleted)
        assertFalse(actual = second.isCompleted)
        assertTrue(actual = independent.isCompleted)

        release.complete(value = Unit)
        first.await()
        second.await()
        independent.await()
        assertEquals(
            expected = source.toMap(),
            actual = storage.getAll(),
        )
    }

    /** A writer must let its subscription consume every unbuffered event before the source returns. */
    @Test
    fun sourceEmitsDuringForegroundBatch() = runTest {
        val data = MapKeyValueRepo<Int, Int>()
        val changes = MutableSharedFlow<Pair<Int, Int>>()
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Expose a rendezvous stream for observing the foreground batch. */
            override val onNewValue = changes

            /** Publish the entire batch synchronously before foreground cache mirroring can start. */
            override suspend fun set(toSet: Map<Int, Int>) {
                data.set(toSet = toSet)
                toSet.forEach { (key, value) ->
                    changes.emit(value = key to value)
                }
            }
        }
        val cache = MapKeyValueRepo<Int, Int>()
        val repo = AutoRecacheKeyValueRepo(
            kvRepo = source,
            scope = backgroundScope,
            kvCache = cache,
            idGetter = {
                it
            },
        )
        runCurrent()
        assertEquals(
            expected = 1,
            actual = changes.subscriptionCount.value,
        )

        val batch = (1..8).associateWith {
            it
        }
        withTimeout(timeMillis = 1_000L) {
            repo.set(toSet = batch)
        }
        runCurrent()
        assertEquals(
            expected = batch,
            actual = cache.getAll(),
        )
    }
}
