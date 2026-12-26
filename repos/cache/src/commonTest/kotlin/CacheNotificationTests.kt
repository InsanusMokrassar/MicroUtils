import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.WriteCRUDRepo
import dev.inmo.micro_utils.repos.cache.KeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.KeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.WriteCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.cache.SimpleKVCache
import dev.inmo.micro_utils.repos.cache.fallback.crud.AutoRecacheWriteCRUDRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalue.AutoRecacheWriteKeyValueRepo
import dev.inmo.micro_utils.repos.cache.full.FullWriteKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullKeyValueCacheRepo
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Compare source and raw cache after delayed notifications, before reads can repair the cache. */
@OptIn(ExperimentalCoroutinesApi::class)
class CacheNotificationTests {
    /** A list replacement must reach storage intact even before a cached prefix has been refreshed. */
    @Test
    fun listReplacementOverCachedValuesDoesNotAppendThePreviousList() = runTest {
        val source = MapKeyValueRepo<Int, List<Int>>(
            map = mutableMapOf(1 to listOf(element = 1)),
        )
        val lists = KeyValueCacheRepo(
            kvRepo = source,
            kvCache = SimpleKVCache(cachedValuesCount = 2),
            scope = backgroundScope,
        ).asKeyValuesRepo()
        assertEquals(
            expected = listOf(element = 1),
            actual = lists.getAll(k = 1),
        )

        val replacement = mapOf(pair = 1 to (1..3).toList())
        lists.set(toSet = replacement)
        assertEquals(
            expected = replacement,
            actual = source.getAll(),
        )
        runCurrent()
        assertEquals(
            expected = replacement,
            actual = lists.getAll(),
        )
    }

    /** An older removal cannot undo a later append of the same value to a cached list. */
    @Test
    fun boundedListsReloadOnlyCachedKeys() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        source.set(toSet = mapOf(pair = 1 to listOf(element = 0)))
        val cache = SimpleKVCache<Int, List<Int>>(cachedValuesCount = 2)
        val repo = KeyValuesCacheRepo(
            parentRepo = source,
            kvCache = cache,
            scope = backgroundScope,
        )
        runCurrent()
        repo.getAll(k = 1)

        val change = mapOf(pair = 1 to listOf(element = 7))
        source.add(toAdd = change)
        source.remove(toRemove = change)
        source.add(toAdd = change)
        source.add(toAdd = mapOf(pair = 2 to listOf(element = 9)))
        runCurrent()

        assertEquals(
            expected = source.getAll(k = 1),
            actual = cache.get(k = 1),
        )
        assertFalse(actual = cache.contains(key = 2))
    }

    /** A write before the dispatcher runs must already reach the bounded list cache. */
    @Test
    fun listSubscriptionStartsImmediately() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        source.set(toSet = mapOf(pair = 1 to listOf(element = 0)))
        val cache = SimpleKVCache<Int, List<Int>>(cachedValuesCount = 2)
        val repo = KeyValuesCacheRepo(
            parentRepo = source,
            kvCache = cache,
            scope = backgroundScope,
        )
        repo.getAll(k = 1)
        repo.add(toAdd = mapOf(pair = 1 to listOf(element = 7)))
        runCurrent()

        assertEquals(
            expected = source.getAll(),
            actual = cache.getAll(),
        )
    }

    /** A removal by value can depend entirely on an event emitted in the constructor's turn. */
    @Test
    fun keySubscriptionsStartImmediately() = runTest {
        val source = MapKeyValueRepo(map = mutableMapOf(1 to 7))
        val cache = SimpleKVCache<Int, Int>(cachedValuesCount = 2)
        val bounded = KeyValueCacheRepo(
            kvRepo = source,
            kvCache = cache,
            scope = backgroundScope,
        )
        val direct = DirectFullKeyValueCacheRepo(
            kvRepo = source,
            kvCache = MapKeyValueRepo(map = mutableMapOf(1 to 7)),
            scope = backgroundScope,
            skipStartInvalidate = true,
        )
        bounded.get(k = 1)
        direct.unsetWithValues(toUnset = listOf(element = 7))
        runCurrent()

        assertFalse(actual = direct.contains(key = 1))
        assertFalse(actual = cache.contains(key = 1))
    }

    /** Assignments and removals use different flows and may be collected in the opposite order. */
    @Test
    fun recreatedKeysSurviveDelayedRemovals() = runTest {
        val source = MapKeyValueRepo<Int, Int>()
        val bounded = SimpleKVCache<Int, Int>(cachedValuesCount = 2)
        val direct = MapKeyValueRepo<Int, Int>()
        val full = MapKeyValueRepo<Int, Int>()
        val fallback = MapKeyValueRepo<Int, Int>()
        KeyValueCacheRepo(
            kvRepo = source,
            kvCache = bounded,
            scope = backgroundScope,
        )
        DirectFullKeyValueCacheRepo(
            kvRepo = source,
            kvCache = direct,
            scope = backgroundScope,
            skipStartInvalidate = true,
        )
        FullWriteKeyValueCacheRepo(
            parentRepo = source,
            kvCache = full,
            scope = backgroundScope,
        )
        AutoRecacheWriteKeyValueRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = fallback,
        )
        runCurrent()

        source.set(toSet = mapOf(pair = 1 to 7))
        source.unset(toUnset = listOf(element = 1))
        source.set(toSet = mapOf(pair = 1 to 8))
        runCurrent()

        for (cache in listOf(
            bounded,
            direct,
            full,
            fallback,
        )) {
            assertEquals(
                expected = source.getAll(),
                actual = cache.getAll(),
            )
        }
    }

    /** Use each input as its own ID so the same object can be created more than once. */
    private fun objects() = MapCRUDRepo<Int, Int, Int>(
        updateCallback = { value, _, _ ->
            value
        },
        createCallback = {
            it to it
        },
    )

    /** A delayed delete for a reused ID must not evict a newly created object. */
    @Test
    fun recreatedObjectsSurviveDelayedDeletions() = runTest {
        val source = objects()
        val direct = MapKeyValueRepo<Int, Int>()
        val fallback = MapKeyValueRepo<Int, Int>()
        DirectFullCRUDCacheRepo(
            crudRepo = source,
            kvCache = direct,
            scope = backgroundScope,
            skipStartInvalidate = true,
            idGetter = {
                it
            },
        )
        AutoRecacheWriteCRUDRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = fallback,
            idGetter = {
                it
            },
        )
        runCurrent()

        source.create(values = listOf(element = 7))
        source.deleteById(ids = listOf(element = 7))
        source.create(values = listOf(element = 7))
        runCurrent()

        assertEquals(
            expected = source.getAll(),
            actual = direct.getAll(),
        )
        assertEquals(
            expected = source.getAll(),
            actual = fallback.getAll(),
        )
    }

    /** A pending creation must never put a deleted record back, even before the next refresh. */
    @Test
    fun delayedLookupCannotUndoDirectDeletion() = runTest {
        val data = objects()
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val source = object : CRUDRepo<Int, Int, Int> by data {
            /** Capture the record before the direct deletion and finish the lookup afterwards. */
            override suspend fun getById(id: Int): Int? {
                val value = data.getById(id = id)
                if (id == 7 && started.complete(value = Unit)) {
                    release.await()
                }
                return value
            }
        }
        val storage = MapKeyValueRepo<Int, Int>()
        val assignments = mutableListOf<Int>()
        backgroundScope.launch {
            storage.onNewValue.collect {
                assignments.add(element = it.first)
            }
        }
        val repo = DirectFullCRUDCacheRepo(
            crudRepo = source,
            kvCache = storage,
            scope = backgroundScope,
            skipStartInvalidate = true,
            idGetter = { it },
        )

        data.create(values = listOf(7, 8))
        started.await()
        repo.deleteById(ids = listOf(element = 7))
        release.complete(value = Unit)
        runCurrent()

        assertFalse(actual = 7 in assignments)
        assertEquals(
            expected = data.getAll(),
            actual = storage.getAll(),
        )
    }

    /** A snapshot installed by the read delegate must invalidate an earlier background lookup. */
    @Test
    fun delayedLookupCannotOverwriteReplacedSnapshot() = runTest {
        val data = objects()
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val source = object : CRUDRepo<Int, Int, Int> by data {
            /** The explicit reload is the only notification of the replacement. */
            override val updatedObjectsFlow = emptyFlow<Int>()

            /** Let the reload finish between reading the original value and returning it. */
            override suspend fun getById(id: Int): Int? {
                val value = data.getById(id = id)
                if (started.complete(value = Unit)) {
                    release.await()
                }
                return value
            }
        }
        val repo = DirectFullCRUDCacheRepo(
            crudRepo = source,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
            idGetter = { it },
        )

        data.create(values = listOf(element = 7))
        started.await()
        data.update(
            id = 7,
            value = 17,
        )
        repo.invalidate()
        release.complete(value = Unit)
        runCurrent()

        assertEquals(
            expected = data.getAll(),
            actual = repo.getAll(),
        )
    }

    /** A second notification during a suspended read must trigger another read for the same key. */
    @Test
    fun pendingReadDoesNotSwallowTheNextChange() = runTest {
        val data = MapKeyValueRepo<Int, Int>()
        val release = CompletableDeferred<Unit>()
        val reads = mutableListOf<Int>()
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Capture each lookup before allowing the pending result to return. */
            override suspend fun get(k: Int): Int? {
                reads.add(element = k)
                return data.get(k = k).also {
                    release.await()
                }
            }
        }
        val cache = MapKeyValueRepo<Int, Int>()
        DirectFullKeyValueCacheRepo(
            kvRepo = source,
            kvCache = cache,
            scope = backgroundScope,
            skipStartInvalidate = true,
        )

        data.set(toSet = mapOf(pair = 1 to 7))
        runCurrent()
        repeat(times = 5) {
            data.set(toSet = mapOf(pair = 1 to 8))
        }
        runCurrent()
        release.complete(value = Unit)
        runCurrent()

        assertEquals(
            expected = List(size = 2) {
                1
            },
            actual = reads,
        )
        assertEquals(
            expected = data.getAll(),
            actual = cache.getAll(),
        )
    }

    /** A timeout local to a refresh must not cancel delivery of later source events. */
    @Test
    fun failedLookupKeepsTheWorkerAvailable() = runTest {
        val data = MapKeyValueRepo<Int, Int>()
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Simulate a single failed request without cancelling the cache scope. */
            override suspend fun get(k: Int): Int? {
                if (k == 1) {
                    withTimeout(timeMillis = 1L) {
                        awaitCancellation()
                    }
                }
                return data.get(k = k)
            }
        }
        val cache = MapKeyValueRepo<Int, Int>()
        AutoRecacheWriteKeyValueRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = cache,
        )

        data.set(toSet = mapOf(pair = 1 to 7))
        runCurrent()
        data.set(toSet = mapOf(pair = 2 to 8))
        runCurrent()
        testScheduler.advanceTimeBy(delayTimeMillis = 2L)
        runCurrent()

        assertEquals(
            expected = 8,
            actual = cache.get(k = 2),
        )
    }

    /** A true write-only delegate still supplies usable event payloads without a read API. */
    @Test
    fun writeOnlyEventsStillPopulateTheCache() = runTest {
        val source = objects()
        val writer = object : WriteCRUDRepo<Int, Int, Int> by source {
        }
        val cache = MapKeyValueRepo<Int, Int>()
        WriteCRUDCacheRepo(
            parentRepo = writer,
            kvCache = cache,
            scope = backgroundScope,
            idGetter = {
                it
            },
        )
        source.create(values = listOf(element = 7))
        runCurrent()
        assertEquals(
            expected = source.getAll(),
            actual = cache.getAll(),
        )
    }

    /** Stopping all public subscriptions must also cancel a suspended refresh. */
    @Test
    fun cancelledCollectorsReleaseTheirWorker() = runTest {
        val data = objects()
        val started = CompletableDeferred<Unit>()
        val source = object : CRUDRepo<Int, Int, Int> by data {
            /** Block until the worker stops, independently of the source collectors. */
            override suspend fun getById(id: Int): Int? {
                started.complete(value = Unit)
                awaitCancellation()
            }
        }

        withTimeout(timeMillis = 1_000L) {
            val repo = WriteCRUDCacheRepo(
                parentRepo = source,
                kvCache = MapKeyValueRepo(),
                scope = this,
                idGetter = {
                    it
                },
            )
            data.create(values = listOf(element = 7))
            started.await()
            repo.createdObjectsFlowJob.cancel()
            repo.updatedObjectsFlowJob.cancel()
            repo.deletedObjectsFlowJob.cancel()
        }
    }
}
