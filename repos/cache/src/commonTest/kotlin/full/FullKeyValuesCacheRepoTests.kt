package full

import com.benasher44.uuid.uuid4
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.cache.full.FullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullReadKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.pagination.maxPagePagination
import korlibs.time.days
import korlibs.time.seconds
import korlibs.time.years
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class FullKeyValuesCacheRepoTests {
    @Test
    fun countsAllValuesWithPartiallyPopulatedCache() = runTest {
        val parentRepo = MapKeyValuesRepo<String, String>()
        parentRepo.set(mapOf("first" to listOf("one", "two"), "second" to listOf("three")))
        val cache = MapKeyValueRepo<String, List<String>>()
        val repo = FullKeyValuesCacheRepo(parentRepo, cache, skipStartInvalidate = true)

        assertEquals(2L, repo.count("first"))
        assertFalse(cache.contains("second"))
        assertEquals(3L, repo.count())
    }

    @Test
    fun directCacheCountsAllCachedValues() = runTest {
        val values = mutableMapOf("first" to listOf("one", "two"), "second" to listOf("three"))
        val parentRepo = MapKeyValuesRepo<String, String>()
        val repo = DirectFullReadKeyValuesCacheRepo(parentRepo, MapKeyValueRepo(values))

        assertEquals(3L, repo.count())
    }

    @Test
    fun countsValuesByKey() = runTest {
        val values = listOf("one", "two", "three")
        val parentRepo = MapKeyValuesRepo<String, String>()
        parentRepo.set(mapOf("first" to values, "second" to listOf("four")))
        val cache = MapKeyValueRepo<String, List<String>>()
        val repo = FullKeyValuesCacheRepo(parentRepo, cache, skipStartInvalidate = true)

        assertEquals(3L, repo.count("first"))
        assertEquals(values, cache.get("first"))
        assertEquals(3L, repo.count("first"))
        assertEquals(1L, repo.count("second"))
        assertEquals(0L, repo.count("missing"))
    }

    @Test
    fun creatingWorksProperly() = runTest(timeout = 120.seconds) {
        val testData = (0 until 1000).associate {
            ("$it-" + uuid4().toString()) to (0 until 1000).map {
                "$it-" + uuid4().toString()
            }.sorted()
        }
        val updatedTestData = testData.keys.associateWith {
            (0 until 1000).map {
                "$it-" + uuid4().toString()
            }.sorted()
        }
        val addedData = testData.keys.associateWith {
            "$it-" + uuid4().toString()
        }
        val kvCache = MapKeyValueRepo<String, List<String>>()
        val kvRepo = MapKeyValuesRepo<String, String>()

        val cacheRepo = FullKeyValuesCacheRepo(
            kvRepo,
            kvCache
        )

        testData.forEach {
            cacheRepo.set(it.key, it.value)
            assertContentEquals(it.value, cacheRepo.getAll(it.key))
            assertContentEquals(it.value, kvRepo.getAll(it.key))
            assertContentEquals(it.value, kvCache.get(it.key) ?.sorted())
        }

        updatedTestData.forEach {
            cacheRepo.set(it.key, it.value)
            assertContentEquals(it.value, cacheRepo.getAll(it.key))
            assertContentEquals(it.value, kvRepo.getAll(it.key))
            assertContentEquals(it.value, kvCache.get(it.key) ?.sorted())
        }

        addedData.forEach {
            cacheRepo.add(it.key, it.value)
            assertTrue(cacheRepo.contains(it.key, it.value))
            assertTrue(kvRepo.contains(it.key, it.value))
            assertTrue(kvCache.get(it.key) !!.contains(it.value))
        }
    }
}
