import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.directlyFullyCached
import dev.inmo.micro_utils.repos.cache.full.fullyCached
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/** Check raw cache entries after direct source writes, before any read can repair a stale entry. */
@OptIn(ExperimentalCoroutinesApi::class)
class KeyValuesCacheNotificationTests {
    /** Refresh changed keys only. A repeated append of an existing value produces no notification. */
    private suspend fun TestScope.checkExternalWrites(
        wrap: (KeyValuesRepo<Int, Int>, MapKeyValueRepo<Int, List<Int>>) -> KeyValuesRepo<Int, Int>,
    ) {
        val data = MapKeyValuesRepo<Int, Int>()
        val reads = mutableListOf<Int>()
        var snapshots = 0
        val source = object : KeyValuesRepo<Int, Int> by data {
            /** Record per-key reloads to detect a missed notification or a scan of unrelated keys. */
            override suspend fun getAll(
                k: Int,
                reversed: Boolean,
            ): List<Int> {
                reads.add(element = k)
                return data.getAll(
                    k = k,
                    reversed = reversed,
                )
            }

            /** Count complete reloads independently of reads by key. */
            override suspend fun getAll(reverseLists: Boolean): Map<Int, List<Int>> {
                snapshots++
                return data.getAll(reverseLists = reverseLists)
            }
        }
        val cache = MapKeyValueRepo<Int, List<Int>>()
        val repo = wrap(source, cache)
        runCurrent()
        val initialSnapshots = snapshots

        /** Compare the raw cache before checking the wrapper's public result. */
        suspend fun checkCache(
            key: Int,
            changed: Boolean = true,
        ) {
            runCurrent()
            assertEquals(
                expected = initialSnapshots,
                actual = snapshots,
            )
            assertEquals(
                expected = if (changed) setOf(element = key) else emptySet(),
                actual = reads.toSet(),
            )
            assertEquals(
                expected = data.getAll(),
                actual = cache.getAll(),
            )
            assertEquals(
                expected = data.getAll(k = key),
                actual = repo.getAll(k = key),
            )
            reads.clear()
        }

        val repeated = listOf(
            7,
            8,
            8,
        )
        data.set(toSet = mapOf(pair = 2 to repeated))
        checkCache(key = 2)
        data.add(toAdd = mapOf(pair = 1 to repeated))
        checkCache(key = 1)
        data.add(toAdd = mapOf(pair = 1 to listOf(element = 7)))
        checkCache(
            key = 1,
            changed = false,
        )
        data.remove(toRemove = mapOf(pair = 1 to listOf(element = 7)))
        checkCache(key = 1)
        data.set(toSet = mapOf(pair = 1 to repeated.reversed()))
        checkCache(key = 1)
        data.clear(k = 1)
        checkCache(key = 1)
        data.clear(k = 2)
        data.add(toAdd = mapOf(pair = 2 to repeated))
        checkCache(key = 2)
        data.set(toSet = mapOf(pair = 2 to emptyList()))
        checkCache(key = 2)
    }

    /** Full must follow external changes even when initial invalidation is skipped. */
    @Test
    fun fullFollowsExternalWrites() = runTest {
        checkExternalWrites { source, cache ->
            FullKeyValuesCacheRepo(
                kvsRepo = source,
                kvCache = cache,
                scope = backgroundScope,
                skipStartInvalidate = true,
            )
        }
    }

    /** DirectFull must update raw cache entries because reads never consult the source. */
    @Test
    fun directFullFollowsExternalWrites() = runTest {
        checkExternalWrites { source, cache ->
            DirectFullKeyValuesCacheRepo(
                kvsRepo = source,
                kvCache = cache,
                scope = backgroundScope,
            )
        }
    }

    /** AutoRecache must react before the next scheduled reload. */
    @Test
    fun autoRecacheFollowsExternalWrites() = runTest {
        checkExternalWrites { source, cache ->
            AutoRecacheKeyValuesRepo(
                kvsRepo = source,
                kvCache = cache,
                scope = backgroundScope,
            )
        }
    }

    /** Subscriptions must exist before a hot source publishes its first change. */
    @Test
    fun immediateWritesReachBothCaches() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        val full = MapKeyValueRepo<Int, List<Int>>()
        val direct = MapKeyValueRepo<Int, List<Int>>()
        FullKeyValuesCacheRepo(
            kvsRepo = source,
            kvCache = full,
            scope = backgroundScope,
            skipStartInvalidate = true,
        )
        DirectFullKeyValuesCacheRepo(
            kvsRepo = source,
            kvCache = direct,
            scope = backgroundScope,
            skipStartInvalidate = true,
        )

        source.add(toAdd = mapOf(pair = 1 to listOf(element = 7)))
        runCurrent()
        assertEquals(
            expected = source.getAll(),
            actual = full.getAll(),
        )
        assertEquals(
            expected = source.getAll(),
            actual = direct.getAll(),
        )
    }

    /** A slow snapshot taken before an append must not replace the newer list from the notification. */
    @Test
    fun changesDuringInitialLoadSurviveTheSnapshot() = runTest {
        val data = MapKeyValuesRepo<Int, Int>()
        data.set(toSet = mapOf(pair = 1 to listOf(element = 7)))
        val release = CompletableDeferred<Unit>()
        val source = object : KeyValuesRepo<Int, Int> by data {
            /** Hold each initial snapshot until the newer value has been published. */
            override suspend fun getAll(reverseLists: Boolean): Map<Int, List<Int>> {
                val snapshot = data.getAll(reverseLists = reverseLists)
                release.await()
                return snapshot
            }
        }
        val full = MapKeyValueRepo<Int, List<Int>>()
        val direct = MapKeyValueRepo<Int, List<Int>>()
        val fallback = MapKeyValueRepo<Int, List<Int>>()
        source.fullyCached(
            kvCache = full,
            scope = backgroundScope,
        )
        source.directlyFullyCached(
            kvCache = direct,
            scope = backgroundScope,
        )
        AutoRecacheKeyValuesRepo(
            kvsRepo = source,
            kvCache = fallback,
            scope = backgroundScope,
        )
        runCurrent()
        data.add(toAdd = mapOf(pair = 1 to listOf(element = 8)))
        runCurrent()
        release.complete(value = Unit)
        runCurrent()

        for (cache in listOf(full, direct, fallback)) {
            assertEquals(
                expected = data.getAll(),
                actual = cache.getAll(),
            )
        }
    }

    /** Replayed synchronous notifications must not block the write or duplicate a stored value. */
    @Test
    fun unbufferedBatchCompletesUnderWriteLock() = runTest {
        val data = MapKeyValuesRepo<Int, Int>()
        val changes = MutableSharedFlow<Pair<Int, Int>>()
        val source = object : KeyValuesRepo<Int, Int> by data {
            /** No buffer is available to release a blocked collector. */
            override val onNewValue = changes

            /** Simulate a source replaying each notification while its write is still in progress. */
            override suspend fun add(toAdd: Map<Int, List<Int>>) {
                data.add(toAdd = toAdd)
                toAdd.forEach { (key, values) ->
                    values.forEach { value ->
                        repeat(times = 100) {
                            changes.emit(value = key to value)
                        }
                    }
                }
            }
        }
        val repo = FullKeyValuesCacheRepo(
            kvsRepo = source,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
        )
        runCurrent()
        val batch = mapOf(pair = 1 to listOf(element = 7))
        withTimeout(timeMillis = 1_000L) {
            repo.add(toAdd = batch)
        }
        runCurrent()
        assertEquals(
            expected = batch.getValue(key = 1),
            actual = repo.getAll(k = 1),
        )
    }
}
