import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.WriteKeyValueRepo
import dev.inmo.micro_utils.repos.cache.cache.SimpleKVCache
import dev.inmo.micro_utils.repos.cache.fallback.keyvalue.AutoRecacheWriteKeyValueRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheWriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullCRUDCacheRepo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/** Check the storage calls made for source events queued before the dispatcher runs. */
@OptIn(ExperimentalCoroutinesApi::class)
class CacheBatchTests {
    /** Record each batch before forwarding it to the preloaded [storage]. */
    private class RecordingCache<Value>(
        private val storage: KeyValueRepo<Int, Value>,
    ) : KeyValueRepo<Int, Value> by storage {
        /** A snapshot of the entries passed to each set call. */
        private val assignments = mutableListOf<Map<Int, Value>>()
        /** A snapshot of the keys passed to each unset call, including duplicates. */
        private val removals = mutableListOf<List<Int>>()

        /** Keep the original call boundary even if the caller reuses the map. */
        override suspend fun set(toSet: Map<Int, Value>) {
            assignments.add(element = toSet.toMap())
            storage.set(toSet = toSet)
        }

        /** Keep the original call boundary even if the caller reuses the list. */
        override suspend fun unset(toUnset: List<Int>) {
            removals.add(element = toUnset.toList())
            storage.unset(toUnset = toUnset)
        }

        /** Expect one call per operation without imposing an order across source flows. */
        fun assertBatch(
            stored: Map<Int, Value>,
            removed: List<Int>,
        ) {
            assertEquals(
                expected = stored,
                actual = assignments.single(),
            )
            assertEquals(
                expected = removed.sorted(),
                actual = removals.single().sorted(),
            )
        }
    }

    /** Seed the cache from the source without recording a setup write. */
    private fun <Value> Map<Int, Value>.recordingCache() = RecordingCache(
        storage = MapKeyValueRepo(map = toMutableMap()),
    )

    /** The fallback receives each key's final assignment once and leaves unrelated keys alone. */
    @Test
    fun fallbackBatchesReplacementsAndRemovals() = runTest {
        val source = MapKeyValueRepo<Int, Int>()
        source.set(
            toSet = (3..5).associateWith {
                it
            },
        )
        val cache = source.getAll().recordingCache()
        AutoRecacheWriteKeyValueRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = cache,
        )

        val stored = (1..2).associateWith {
            it
        }
        val removed = (3..4).toList()
        source.set(toSet = mapOf(pair = 3 to 0))
        source.unset(toUnset = removed)
        source.set(toSet = stored)
        runCurrent()

        cache.assertBatch(
            stored = stored,
            removed = removed,
        )
    }

    /** A failed lookup leaves the old value in place while other changes share one batch. */
    @Test
    fun fallbackSkipsOnlyTheTimedOutKey() = runTest {
        val data = MapKeyValueRepo(
            map = (1..5).associateWith {
                it
            }.toMutableMap(),
        )
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Time out the first read without cancelling the worker. */
            override suspend fun get(k: Int): Int? {
                if (k == 1) {
                    withTimeout(timeMillis = 1L) {
                        awaitCancellation()
                    }
                }
                return data.get(k = k)
            }
        }
        val cache = data.getAll().recordingCache()
        AutoRecacheWriteKeyValueRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = cache,
        )

        val updates = (1..3).associateWith {
            it * 10
        }
        val removed = (4..5).toList()
        data.set(toSet = updates)
        data.unset(toUnset = removed)
        testScheduler.advanceTimeBy(delayTimeMillis = 2L)
        runCurrent()

        cache.assertBatch(
            stored = updates - 1,
            removed = removed,
        )
        assertEquals(
            expected = 1,
            actual = cache.get(k = 1),
        )
    }

    /** Combine payloads from a write-only delegate with the latest value winning for each key. */
    @Test
    fun writeOnlyCacheBatchesAssignmentsAndRemovals() = runTest {
        val source = MapKeyValueRepo<Int, Int>()
        val removed = (3..4).toList()
        source.set(
            toSet = removed.associateWith {
                it
            },
        )
        val cache = source.getAll().recordingCache()
        val writer = object : WriteKeyValueRepo<Int, Int> by source {
        }
        AutoRecacheWriteKeyValueRepo(
            originalRepo = writer,
            scope = backgroundScope,
            kvCache = cache,
        )

        source.set(toSet = mapOf(pair = 1 to 0))
        source.set(
            toSet = (1..2).associateWith {
                it
            },
        )
        source.unset(toUnset = removed)
        runCurrent()

        cache.assertBatch(
            stored = source.getAll(),
            removed = removed,
        )
    }

    /** Forward a full batch to storage and retain write-order eviction on larger updates. */
    @Test
    fun boundedCacheBatchesStorageWritesInEvictionOrder() = runTest {
        val storage = emptyMap<Int, Int>().recordingCache()
        val cache = SimpleKVCache(
            cachedValuesCount = 3,
            kvParent = storage,
        )
        val first = (1..3).associateWith {
            it
        }
        cache.set(toSet = first)
        cache.unset(toUnset = first.keys.toList())
        storage.assertBatch(
            stored = first,
            removed = first.keys.toList(),
        )

        cache.set(toSet = first)
        cache.set(
            toSet = listOf(
                2,
                4,
                5,
                6,
            ).associateWith {
                it * 10
            },
        )
        assertEquals(
            expected = (4..6).associateWith {
                it * 10
            },
            actual = cache.getAll(),
        )
    }

    /** Addition and removal events share a batch with each new value listed once. */
    @Test
    fun fullCacheBatchesOrderedListsAndClears() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        source.add(
            toAdd = (1..4).associateWith {
                listOf(
                    it,
                    7,
                )
            },
        )
        val cache = source.getAll().recordingCache()
        FullKeyValuesCacheRepo(
            kvsRepo = source,
            kvCache = cache,
            scope = backgroundScope,
            skipStartInvalidate = true,
        )

        source.add(
            toAdd = mapOf(
                pair = 1 to listOf(
                    7,
                    8,
                    8,
                ),
            ),
        )
        source.removeWithValue(v = 2)
        source.clear(k = 3)
        source.clear(k = 4)
        runCurrent()

        cache.assertBatch(
            stored = source.getAll(),
            removed = (3..4).toList(),
        )
    }

    /** Remove matching values in one direct batch even when subscriptions are disabled. */
    @Suppress("DEPRECATION")
    @Test
    fun fallbackRemovesMatchingValuesAndBatchesSurvivors() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        val repeated = listOf(
            0,
            0,
        )
        source.add(
            toAdd = (1..4).associateWith {
                if (it <= 2) repeated + it else repeated
            },
        )
        val cache = source.getAll().recordingCache()
        val writer = AutoRecacheWriteKeyValuesRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = cache,
            observeChanges = false,
        )
        writer.remove(
            toRemove = (1..4).associateWith {
                listOf(element = 0)
            },
        )
        val remaining = (1..2).associateWith {
            listOf(element = it)
        }
        cache.assertBatch(
            stored = remaining,
            removed = (3..4).toList(),
        )
        assertEquals(
            expected = remaining,
            actual = cache.getAll(),
        )
    }

    /** A creation and an update share one assignment batch alongside a batch of deleted IDs. */
    @Test
    fun directCacheBatchesCreatedUpdatedAndDeletedRecords() = runTest {
        val source = MapCRUDRepo<Pair<Int, Int>, Int, Pair<Int, Int>>(
            updateCallback = { value, _, _ ->
                value
            },
            createCallback = {
                it.first to it
            },
        )
        source.create(
            values = (2..4).map {
                it to 0
            },
        )
        val cache = source.getAll().recordingCache()
        DirectFullCRUDCacheRepo(
            crudRepo = source,
            kvCache = cache,
            scope = backgroundScope,
            skipStartInvalidate = true,
            idGetter = {
                it.first
            },
        )

        val removed = (3..4).toList()
        source.create(values = listOf(element = 1 to 7))
        source.update(
            id = 2,
            value = 2 to 8,
        )
        source.deleteById(ids = removed)
        runCurrent()

        cache.assertBatch(
            stored = source.getAll(),
            removed = removed,
        )
    }
}
