import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.KeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.ReadKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.ReadKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.cache.SimpleKVCache
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Checks reads and updates through bounded caches backed by in-memory repositories. */
class CacheRegressionTests {
    /** A cold read must finish within the same virtual timeout as a cached read. */
    @Test
    fun R08ValuesCompleteOnColdAndWarmCache() = runTest {
        val source = MapKeyValueRepo(map = mutableMapOf(1 to 7))
        val repo = ReadKeyValueCacheRepo(
            parentRepo = source,
            kvCache = SimpleKVCache(cachedValuesCount = 4),
        )
        val page = FirstPagePagination(size = 1)

        repeat(times = 2) {
            assertEquals(
                expected = source.values(pagination = page),
                actual = withTimeout(timeMillis = 500L) {
                    repo.values(pagination = page)
                },
            )
        }
    }

    /** Reading a page must allow the missing list to be cached before the next read. */
    @Test
    fun R08GetCompletesOnColdAndWarmCache() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        source.set(toSet = mapOf(pair = 1 to (7..8).toList()))
        val repo = ReadKeyValuesCacheRepo(
            parentRepo = source,
            kvCache = SimpleKVCache(cachedValuesCount = 4),
        )
        val page = FirstPagePagination(size = 1)

        repeat(times = 2) {
            assertEquals(
                expected = listOf(element = 7),
                actual = withTimeout(timeMillis = 500L) {
                    repo.get(
                        k = 1,
                        pagination = page,
                    ).results
                },
            )
        }
    }

    /** Clearing the queue must also remove every entry from the backing store. */
    @Test
    fun R13ClearRemovesQueuedEntries() = runTest {
        val cache = SimpleKVCache<Int, Int>(cachedValuesCount = 4)
        cache.set(toSet = mapOf(pair = 1 to 7))
        cache.clear()

        assertTrue(actual = cache.getAll().isEmpty())
        assertEquals(
            expected = 0L,
            actual = cache.count(),
        )
    }

    /** After an observed replacement, both the stored list and a warm read must match the source. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun R17SetReplacesCachedValues() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        source.set(toSet = mapOf(pair = 1 to listOf(element = 7)))
        val cache = SimpleKVCache<Int, List<Int>>(cachedValuesCount = 4)
        val repo = KeyValuesCacheRepo(
            parentRepo = source,
            kvCache = cache,
            scope = backgroundScope,
        )
        runCurrent()
        repo.getAll(k = 1)

        repo.set(toSet = mapOf(pair = 1 to listOf(element = 8)))
        runCurrent()

        assertEquals(
            expected = listOf(element = 8),
            actual = cache.get(k = 1),
        )
        assertEquals(
            expected = source.getAll(k = 1),
            actual = repo.getAll(k = 1),
        )

        repo.set(toSet = mapOf(pair = 1 to emptyList()))
        runCurrent()
        assertTrue(actual = repo.getAll(k = 1).isEmpty())
    }

    /** Reverse-first reads must preserve forward ordering and missing keys must stay absent. */
    @Test
    fun R18ReverseReadPreservesOrderAndKeyPresence() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        val values = (7..8).toList()
        source.set(toSet = mapOf(pair = 1 to values))
        val repo = ReadKeyValuesCacheRepo(
            parentRepo = source,
            kvCache = SimpleKVCache(cachedValuesCount = 4),
        )

        assertEquals(
            expected = values.reversed(),
            actual = repo.getAll(
                k = 1,
                reversed = true,
            ),
        )
        assertEquals(
            expected = values,
            actual = repo.getAll(k = 1),
        )
        assertTrue(actual = repo.getAll(k = 2).isEmpty())
        assertFalse(actual = repo.contains(k = 2))
    }
}
