import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.MapWriteKeyValuesRepo
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.KeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.cache.SimpleKVCache
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheWriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullWriteKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullWriteKeyValuesCacheRepo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Check value order and uniqueness per key after writes and event delivery across caches. */
@OptIn(ExperimentalCoroutinesApi::class)
class CachePairRegressionTests {
    /** Compare storage, raw cache entries and public reads after repeated inputs and writes. */
    private suspend fun TestScope.checkPairs(
        wrap: (KeyValuesRepo<Int, Int>, SimpleKVCache<Int, List<Int>>) -> WriteKeyValuesRepo<Int, Int>,
    ) {
        val repeated = listOf(
            7,
            8,
            8,
            7,
        )
        val source = MapKeyValuesRepo(
            map = mutableMapOf(
                1 to repeated.toMutableList(),
                2 to repeated.toMutableList(),
                3 to mutableListOf(7),
                4 to mutableListOf(8),
            ),
        )
        val cache = SimpleKVCache<Int, List<Int>>(cachedValuesCount = 8)
        cache.set(toSet = source.getAll())
        val repo = wrap(source, cache)
        runCurrent()

        suspend fun checkKey(
            key: Int,
            values: List<Int>,
        ) {
            runCurrent()
            val expected = values.ifEmpty {
                null
            }
            assertEquals(
                expected = expected,
                actual = source.getAll()[key],
            )
            assertEquals(
                expected = expected,
                actual = cache.get(k = key),
            )
            if (repo is KeyValuesRepo<Int, Int>) {
                assertEquals(
                    expected = values,
                    actual = repo.getAll(k = key),
                )
                assertEquals(
                    expected = values.isNotEmpty(),
                    actual = repo.contains(k = key),
                )
            }
        }

        for (key in 1..2) {
            checkKey(
                key = key,
                values = (7..8).toList(),
            )
        }

        if (repo is KeyValuesRepo<Int, Int>) {
            // A persisted entry from before per-key uniqueness can still contain repeated values.
            cache.set(toSet = mapOf(pair = 1 to repeated))
            assertEquals(
                expected = (7..8).toList(),
                actual = repo.getAll(k = 1),
            )
            assertEquals(
                expected = 2L,
                actual = repo.count(k = 1),
            )
            assertEquals(
                expected = 6L,
                actual = repo.count(),
            )
            val page = repo.get(
                k = 1,
                pagination = FirstPagePagination(size = 1),
                reversed = true,
            )
            assertEquals(
                expected = listOf(element = 8),
                actual = page.results,
            )
            assertEquals(
                expected = 2L,
                actual = page.objectsNumber,
            )
            assertEquals(
                expected = source.getAll(reverseLists = true),
                actual = repo.getAll(reverseLists = true),
            )
        }

        repeat(times = 2) {
            repo.add(toAdd = mapOf(pair = 4 to listOf(element = 9)))
        }
        val twice = List(size = 2) {
            10
        }
        repo.add(toAdd = mapOf(pair = 4 to twice))
        checkKey(
            key = 4,
            values = (8..10).toList(),
        )

        repo.set(toSet = mapOf(pair = 4 to twice))
        checkKey(
            key = 4,
            values = listOf(element = 10),
        )
        repo.set(toSet = mapOf(pair = 4 to emptyList()))
        checkKey(
            key = 4,
            values = emptyList(),
        )

        cache.set(toSet = mapOf(pair = 1 to repeated))
        repo.remove(toRemove = mapOf(pair = 1 to listOf(element = 7)))
        checkKey(
            key = 1,
            values = listOf(element = 8),
        )
        repo.remove(toRemove = mapOf(pair = 1 to listOf(element = 8)))
        checkKey(
            key = 1,
            values = emptyList(),
        )

        repo.removeWithValue(v = 7)
        checkKey(
            key = 2,
            values = listOf(element = 8),
        )
        checkKey(
            key = 3,
            values = emptyList(),
        )
    }

    /** Mirror successful writes and forward equal replacements, but skip duplicate-only appends. */
    private suspend fun TestScope.checkWriter(
        wrap: (WriteKeyValuesRepo<Int, Int>, SimpleKVCache<Int, List<Int>>) -> WriteKeyValuesRepo<Int, Int>,
    ) {
        val storage = mutableMapOf<Int, MutableList<Int>>()
        val writer = MapWriteKeyValuesRepo(map = storage)
        val source = object : WriteKeyValuesRepo<Int, Int> by writer {
            /** Reject a specific batch before touching the backing map. */
            override suspend fun set(toSet: Map<Int, List<Int>>) {
                check(value = toSet[1]?.contains(element = -1) != true)
                writer.set(toSet = toSet)
            }
        }
        val cache = SimpleKVCache<Int, List<Int>>(cachedValuesCount = 4)
        val repo = wrap(source, cache)
        val values = mapOf(
            pair = 1 to listOf(
                7,
                8,
                7,
            ),
        )
        val initial = mapOf(pair = 1 to (7..8).toList())
        repo.set(toSet = values)
        runCurrent()
        assertEquals(
            expected = initial,
            actual = cache.getAll(),
        )

        val changes = mutableListOf<Map<Int, List<Int>?>>()
        checkNotNull(value = repo.onListsChanged).onEach {
            changes.add(element = it)
        }.launchIn(scope = backgroundScope)
        runCurrent()

        repo.add(toAdd = values)
        repo.set(toSet = values)
        repo.add(toAdd = values)
        repo.add(
            toAdd = mapOf(
                pair = 1 to listOf(
                    8,
                    6,
                    7,
                    6,
                ),
            ),
        )
        runCurrent()
        val appended = initial.getValue(key = 1) + 6
        assertEquals(
            expected = appended,
            actual = cache.get(k = 1),
        )
        assertEquals(
            expected = listOf<Map<Int, List<Int>?>>(
                initial,
                mapOf(pair = 1 to appended),
            ),
            actual = changes,
        )

        assertFailsWith<IllegalStateException> {
            repo.set(toSet = mapOf(pair = 1 to listOf(element = -1)))
        }
        runCurrent()
        assertEquals(
            expected = storage.toMap(),
            actual = cache.getAll(),
        )

        repo.remove(toRemove = mapOf(pair = 1 to listOf(element = 7)))
        repo.add(toAdd = values)
        repo.removeWithValue(v = 8)
        runCurrent()
        assertEquals(
            expected = listOf(
                6,
                7,
            ),
            actual = cache.get(k = 1),
        )
        repo.clearWithValue(v = 7)
        repo.add(toAdd = values)
        repo.clear(k = 1)
        runCurrent()
        assertEquals(
            expected = emptyMap(),
            actual = cache.getAll(),
        )
    }

    /** R42. Full write-only storage cannot resolve delayed events by reading the source. */
    @Test
    fun R42FullWriterPreservesBatchesWithoutReads() = runTest {
        checkWriter { source, cache ->
            FullWriteKeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = backgroundScope,
            )
        }
    }

    /** R42. DirectFull must also leave the previous list intact on a failed replacement. */
    @Test
    fun R42DirectWriterPreservesBatchesWithoutReads() = runTest {
        checkWriter { source, cache ->
            DirectFullWriteKeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = backgroundScope,
            )
        }
    }

    /** R42. A write-only fallback must account for successful calls exactly once. */
    @Test
    fun R42FallbackWriterPreservesBatchesWithoutReads() = runTest {
        checkWriter { source, cache ->
            AutoRecacheWriteKeyValuesRepo(
                originalRepo = source,
                kvCache = cache,
                scope = backgroundScope,
            )
        }
    }

    /** Verify full-cache writes, including reads of keys deleted by an empty replacement. */
    @Test
    fun R42FullCacheKeepsValuesUnique() = runTest {
        checkPairs { source, cache ->
            FullKeyValuesCacheRepo(
                kvsRepo = source,
                kvCache = cache,
                skipStartInvalidate = true,
            )
        }
    }

    /** Verify direct reads after each synchronous cache mutation. */
    @Test
    fun R42DirectFullCacheKeepsValuesUnique() = runTest {
        checkPairs { source, cache ->
            DirectFullKeyValuesCacheRepo(
                kvsRepo = source,
                kvCache = cache,
                skipStartInvalidate = true,
            )
        }
    }

    /** Verify the full write-only cache after source notifications have been delivered. */
    @Test
    fun R42FullWriterKeepsValuesUnique() = runTest {
        checkPairs { source, cache ->
            FullWriteKeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = backgroundScope,
            )
        }
    }

    /** Verify the direct write-only cache after source notifications have been delivered. */
    @Test
    fun R42DirectFullWriterKeepsValuesUnique() = runTest {
        checkPairs { source, cache ->
            DirectFullWriteKeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = backgroundScope,
            )
        }
    }

    /** Verify a bounded cache after events for each warmed key. */
    @Test
    fun R42BoundedCacheKeepsValuesUnique() = runTest {
        checkPairs { source, cache ->
            KeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = backgroundScope,
            )
        }
    }

    /** Verify that immediate fallback updates and source notifications agree before the next refresh. */
    @Test
    fun R42FallbackCacheKeepsValuesUnique() = runTest {
        checkPairs { source, cache ->
            AutoRecacheKeyValuesRepo(
                kvsRepo = source,
                kvCache = cache,
                scope = backgroundScope,
            )
        }
    }
}
