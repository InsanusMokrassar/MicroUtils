import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.KeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.cache.SimpleKVCache
import dev.inmo.micro_utils.repos.cache.full.FullKeyValueCacheRepo
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Check writes before notification delivery and reads that finish after a conflicting change. */
@OptIn(ExperimentalCoroutinesApi::class, OverrideRequireManualInvalidation::class)
class KeyValueCacheConsistencyTests {
    /** A second operation must append to the replacement even before the worker runs. */
    @Test
    fun appendUsesTheJustReplacedList() = runTest {
        val data = MapKeyValueRepo(map = mutableMapOf(1 to listOf(element = 1)))
        val lists = KeyValueCacheRepo(
            kvRepo = data,
            kvCache = SimpleKVCache(cachedValuesCount = 2),
            scope = backgroundScope,
        ).asKeyValuesRepo()
        lists.getAll(k = 1)

        lists.set(toSet = mapOf(pair = 1 to (5..6).toList()))
        lists.add(toAdd = mapOf(pair = 1 to listOf(element = 7)))

        assertEquals(
            expected = (5..7).toList(),
            actual = data.get(k = 1),
        )
        assertEquals(
            expected = data.get(k = 1),
            actual = lists.getAll(k = 1),
        )
    }

    /** The outer cache must confirm the stored value instead of retaining its old snapshot. */
    @Test
    fun fullCacheConfirmsTheTransformedValue() = runTest {
        val data = MapKeyValueRepo(map = mutableMapOf(1 to 1))
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Store a value distinct from both the request and the previous entry. */
            override suspend fun set(toSet: Map<Int, Int>) {
                data.set(
                    toSet = toSet.mapValues {
                        it.value * 10
                    },
                )
            }
        }
        val inner = KeyValueCacheRepo(
            kvRepo = source,
            kvCache = SimpleKVCache(cachedValuesCount = 2),
            scope = backgroundScope,
        )
        val full = FullKeyValueCacheRepo(
            kvRepo = inner,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
        )
        full.getAll()
        full.set(toSet = mapOf(pair = 1 to 2))
        assertEquals(
            expected = 20,
            actual = full.get(k = 1),
        )
        runCurrent()
        assertEquals(
            expected = data.getAll(),
            actual = full.getAll(),
        )
    }

    /** A failed batch may have changed a prefix of the keys without reporting the outcome. */
    @Test
    fun partialFailureEvictsOnlyRequestedKeysAndPreservesTheError() = runTest {
        val data = MapKeyValueRepo(
            map = (1..3).associateWith {
                it
            }.toMutableMap(),
        )
        val failure = IllegalStateException("second assignment")
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Commit the first assignment and fail before reaching the second one. */
            override suspend fun set(toSet: Map<Int, Int>) {
                data.set(toSet = toSet - 2)
                throw failure
            }
        }
        val cache = SimpleKVCache<Int, Int>(cachedValuesCount = 3)
        val repo = KeyValueCacheRepo(
            kvRepo = source,
            kvCache = cache,
            scope = backgroundScope,
        )
        repo.getAll()
        val thrown = assertFailsWith<IllegalStateException> {
            repo.set(
                toSet = (1..2).associateWith {
                    it * 10
                },
            )
        }

        assertSame(
            expected = failure,
            actual = thrown,
        )
        assertEquals(
            expected = mapOf(pair = 3 to 3),
            actual = cache.getAll(),
        )
        assertEquals(
            expected = 10,
            actual = repo.get(k = 1),
        )
        repo.unset(toUnset = listOf(element = 1))
        assertFalse(actual = repo.contains(key = 1))
    }

    /** An external update can change which keys a value-based deletion will remove. */
    @Test
    fun bulkRemovalsIncludePreloadedAndStaleEntries() = runTest {
        val data = MapKeyValueRepo(map = mutableMapOf(1 to 1))
        val storage = MapKeyValueRepo(map = mutableMapOf(1 to 1))
        val repo = KeyValueCacheRepo(
            kvRepo = data,
            kvCache = SimpleKVCache(
                cachedValuesCount = 2,
                kvParent = storage,
            ),
            scope = backgroundScope,
        )

        data.set(toSet = mapOf(pair = 1 to 2))
        repo.unsetWithValues(toUnset = listOf(element = 2))
        assertNull(actual = repo.get(k = 1))

        data.set(toSet = mapOf(pair = 2 to 3))
        storage.set(toSet = mapOf(pair = 2 to 3))
        repo.clear()
        assertFalse(actual = repo.contains(key = 2))
    }

    /** Hold the old source result and suppress notifications so only the mutation can reject it. */
    private suspend fun TestScope.writeDuringLoad(
        load: suspend KeyValueCacheRepo<Int, Int>.() -> Unit,
        shareCache: Boolean = false,
        write: suspend KeyValueCacheRepo<Int, Int>.() -> Unit,
    ) {
        val data = MapKeyValueRepo(map = mutableMapOf(1 to 1))
        val release = CompletableDeferred<Unit>()
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Keep the worker from repairing a delayed fill after assignment. */
            override val onNewValue = emptyFlow<Pair<Int, Int>>()

            /** Keep the worker from repairing a delayed fill after deletion. */
            override val onValueRemoved = emptyFlow<Int>()

            /** Copy the value before the mutation. */
            override suspend fun get(k: Int) = data.get(k = k).also {
                release.await()
            }

            /** Copy the map before the mutation, allowing subsequent reloads to complete. */
            override suspend fun getAll() = data.getAll().also {
                release.await()
            }
        }
        val storage = SimpleKVCache<Int, Int>(cachedValuesCount = 2)
        val locker = SmartRWLocker()
        val repo = KeyValueCacheRepo(
            kvRepo = source,
            kvCache = storage,
            scope = backgroundScope,
            locker = locker,
        )
        val reader = if (shareCache) {
            KeyValueCacheRepo(
                kvRepo = source,
                kvCache = storage,
                scope = backgroundScope,
                locker = locker,
            )
        } else {
            repo
        }
        val pending = async {
            reader.load()
        }
        runCurrent()
        assertFalse(actual = pending.isCompleted)
        repo.write()
        release.complete(value = Unit)
        pending.await()

        assertEquals(
            expected = data.get(k = 1),
            actual = repo.get(k = 1),
        )
    }

    /** Neither an old value nor an old map can undo a write, even on a cold cache. */
    @Test
    fun delayedReadsCannotRestoreOldEntries() = runTest {
        writeDuringLoad(
            load = {
                get(k = 1)
            },
            shareCache = true,
        ) {
            set(toSet = mapOf(pair = 1 to 2))
        }
        writeDuringLoad(
            load = {
                get(k = 1)
            },
        ) {
            set(toSet = mapOf(pair = 1 to 2))
        }
        writeDuringLoad(
            load = {
                getAll()
            },
        ) {
            unset(toUnset = listOf(element = 1))
        }
        writeDuringLoad(
            load = {
                get(k = 1)
            },
        ) {
            unsetWithValues(toUnset = listOf(element = 1))
        }
        writeDuringLoad(
            load = {
                getAll()
            },
        ) {
            clear()
        }
        writeDuringLoad(
            load = {
                invalidate()
            },
        ) {
            set(toSet = mapOf(pair = 1 to 2))
        }
    }

    /** Delay either a miss or an event lookup while the other path commits a newer value. */
    private suspend fun TestScope.overlapNotification(delayWorker: Boolean) {
        val data = MapKeyValueRepo(map = mutableMapOf(1 to 1))
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val source = object : KeyValueRepo<Int, Int> by data {
            /** A second notification could otherwise hide an incorrect first refresh. */
            override val onNewValue = data.onNewValue.take(count = 1)

            /** Only the first read captures the old value. */
            override suspend fun get(k: Int) = data.get(k = k).also {
                if (started.complete(value = Unit)) release.await()
            }
        }
        val repo = KeyValueCacheRepo(
            kvRepo = source,
            kvCache = SimpleKVCache(cachedValuesCount = 2),
            scope = backgroundScope,
        )
        if (delayWorker) {
            data.set(toSet = mapOf(pair = 1 to 1))
        } else {
            async {
                repo.get(k = 1)
            }
        }
        runCurrent()
        assertTrue(actual = started.isCompleted)

        val writer = if (delayWorker) repo else data
        writer.set(toSet = mapOf(pair = 1 to 2))
        runCurrent()
        release.complete(value = Unit)
        runCurrent()
        assertEquals(
            expected = 2,
            actual = repo.get(k = 1),
        )
    }

    /** A background refresh must reject an older miss and be rejected by a later write. */
    @Test
    fun notificationsAndWritesRejectEachOthersDelayedReads() = runTest {
        overlapNotification(delayWorker = false)
        overlapNotification(delayWorker = true)
    }
}
