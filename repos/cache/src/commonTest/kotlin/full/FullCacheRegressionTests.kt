package full

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.ReadMapCRUDRepo
import dev.inmo.micro_utils.repos.cache.CacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullReadCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullReadKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullReadKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullKeyValuesCacheRepo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Compare full-cache reads with their backing repositories after key and value updates. */
class FullCacheRegressionTests {
    /** Exercise each wrapper with independent storage and no background refresh. */
    private suspend fun checkFullCaches(
        verify: suspend (KeyValuesRepo<Int, Int>, KeyValuesRepo<Int, Int>) -> Unit,
    ) {
        val source = MapKeyValuesRepo<Int, Int>()
        verify(
            source,
            FullKeyValuesCacheRepo(
                kvsRepo = source,
                kvCache = MapKeyValueRepo(),
                skipStartInvalidate = true,
            ),
        )

        val directSource = MapKeyValuesRepo<Int, Int>()
        verify(
            directSource,
            DirectFullKeyValuesCacheRepo(
                kvsRepo = directSource,
                kvCache = MapKeyValueRepo(),
                skipStartInvalidate = true,
            ),
        )
    }

    /** Clearing a value must delete the whole matching key and preserve unrelated keys. */
    @Test
    fun R01ClearWithValueDropsEntireMatchingKey() = runTest {
        checkFullCaches { source, repo ->
            val remaining = mapOf(pair = 2 to listOf(element = 8))
            repo.set(toSet = remaining + (1 to (7..8).toList()))
            repo.getAll()
            repo.clearWithValue(v = 7)

            assertEquals(
                expected = remaining,
                actual = source.getAll(),
            )
            assertEquals(
                expected = remaining,
                actual = repo.getAll(),
            )
        }
    }

    /** Delete one full page, a page plus one, and two pages plus one without skipping shifted keys. */
    @Test
    fun R11ClearWithValueRemovesAllMatchingPages() = runTest {
        val sizes = listOf(
            5,
            6,
            11,
        )
        for (size in sizes) {
            checkFullCaches { source, repo ->
                val remaining = mapOf(pair = 0 to listOf(element = 8))
                val matches = (1..size).associateWith {
                    listOf(element = 7)
                }
                repo.set(toSet = remaining + matches)
                repo.getAll()
                repo.clearWithValue(v = 7)

                assertEquals(
                    expected = remaining,
                    actual = source.getAll(),
                )
                assertEquals(
                    expected = remaining,
                    actual = repo.getAll(),
                )
            }
        }
    }

    /** R29. A page after the last cached key keeps the requested bounds and total in either direction. */
    @Test
    fun R29EmptyKeyPagesRetainBoundsAndTotal() = runTest {
        checkFullCaches { _, repo ->
            repo.set(toSet = mapOf(pair = 1 to listOf(element = 8)))
            repo.getAll()
            val page = Pagination(
                page = 2,
                size = 3,
            )
            for (reversed in listOf(
                false,
                true,
            )) {
                assertEquals(
                    expected = PaginationResult(
                        page = 2,
                        size = 3,
                        objectsNumber = 1L,
                        results = emptyList<Int>(),
                    ),
                    actual = repo.keys(
                        pagination = page,
                        reversed = reversed,
                    ),
                )
            }
        }
    }

    /** Two records let a single cached key differ from a complete snapshot. */
    private val records = (1..2).associateWith {
        it
    }

    /** A single object lookup must preserve complete CRUD reads and counts. */
    @Test
    fun R14PartialCrudCacheReturnsAllRecords() = runTest {
        val repo = FullReadCRUDCacheRepo(
            parentRepo = ReadMapCRUDRepo(map = records),
            kvCache = MapKeyValueRepo(),
            idGetter = {
                it
            },
        )
        repo.getById(id = 1)

        assertEquals(
            expected = 2L,
            actual = repo.count(),
        )
        assertEquals(
            expected = records,
            actual = repo.getAll(),
        )
    }

    /** A single key lookup must preserve complete KV reads and counts. */
    @Test
    fun R14PartialKvCacheReturnsAllRecords() = runTest {
        val repo = FullReadKeyValueCacheRepo(
            parentRepo = MapKeyValueRepo(map = records.toMutableMap()),
            kvCache = MapKeyValueRepo(),
        )
        repo.get(k = 1)

        assertEquals(
            expected = 2L,
            actual = repo.count(),
        )
        assertEquals(
            expected = records,
            actual = repo.getAll(),
        )
    }

    /** A single list lookup must preserve the other lists in a full snapshot. */
    @Test
    fun R14PartialKvsCacheReturnsAllRecords() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        source.set(
            toSet = records.mapValues {
                listOf(element = it.value)
            },
        )
        val repo = FullReadKeyValuesCacheRepo(
            parentRepo = source,
            kvCache = MapKeyValueRepo(),
        )
        repo.getAll(k = 1)

        assertEquals(
            expected = source.getAll(),
            actual = repo.getAll(),
        )
    }

    /** R14. A single cached key cannot determine either the first page or its total. */
    @Test
    fun R14PartialCachesReadCompletePages() = runTest {
        val page = FirstPagePagination(size = 2)
        val expected = records.keys.toList()
        val crud = FullReadCRUDCacheRepo(
            parentRepo = ReadMapCRUDRepo(map = records),
            kvCache = MapKeyValueRepo(),
            idGetter = {
                it
            },
        )
        crud.getById(id = 2)
        assertEquals(
            expected = expected,
            actual = crud.getByPagination(pagination = page).results,
        )

        val kv = FullReadKeyValueCacheRepo(
            parentRepo = MapKeyValueRepo(map = records.toMutableMap()),
            kvCache = MapKeyValueRepo(),
        )
        kv.get(k = 2)
        assertEquals(
            expected = expected,
            actual = kv.keys(pagination = page).results,
        )

        val source = MapKeyValuesRepo<Int, Int>()
        source.set(
            toSet = records.mapValues {
                listOf(element = 7)
            },
        )
        val kvs = FullReadKeyValuesCacheRepo(
            parentRepo = source,
            kvCache = MapKeyValueRepo(),
        )
        kvs.getAll(k = 2)
        assertEquals(
            expected = expected,
            actual = kvs.keys(
                v = 7,
                pagination = page,
            ).results,
        )
    }

    /** Removing an entire KV by value must invalidate the corresponding cached entry. */
    @Test
    fun R15UnsetWithValuesEvictsCachedKey() = runTest {
        val source = MapKeyValueRepo<Int, Int>()
        val repo = FullKeyValueCacheRepo(
            kvRepo = source,
            kvCache = MapKeyValueRepo(),
            skipStartInvalidate = true,
        )
        repo.set(toSet = mapOf(pair = 1 to 7))
        repo.unsetWithValues(toUnset = listOf(element = 7))

        assertTrue(actual = source.getAll().isEmpty())
        assertNull(actual = repo.get(k = 1))
        assertTrue(actual = repo.getAll().isEmpty())
    }

    /** Removing a value must keep its sibling under the same key in storage and in the cache. */
    @Test
    fun R15RemoveWithValueRetainsSibling() = runTest {
        checkFullCaches { source, repo ->
            repo.set(toSet = mapOf(pair = 1 to (7..8).toList()))
            repo.getAll()
            repo.removeWithValue(v = 7)
            val remaining = mapOf(pair = 1 to listOf(element = 8))

            assertEquals(
                expected = remaining,
                actual = source.getAll(),
            )
            assertEquals(
                expected = remaining,
                actual = repo.getAll(),
            )
        }
    }

    /** An uneven number of cached values must still fill the first reversed page. */
    @Test
    fun R25ReverseValuesReturnFullFirstPage() = runTest {
        checkFullCaches { _, repo ->
            repo.set(toSet = mapOf(pair = 1 to (1..5).toList()))

            assertEquals(
                expected = PaginationResult(
                    page = 0,
                    size = 2,
                    results = (5 downTo 4).toList(),
                    objectsNumber = 5L,
                ),
                actual = repo.get(
                    k = 1,
                    pagination = FirstPagePagination(size = 2),
                    reversed = true,
                ),
            )
        }
    }

    /** An append after invalidation must update both stores once and leave older snapshots unchanged. */
    @Test
    fun R16AddAfterInvalidateAppendsOnce() = runTest {
        checkFullCaches { source, repo ->
            val initial = mapOf(pair = 1 to listOf(element = 8))
            source.set(toSet = initial)
            (repo as CacheRepo).invalidate()
            val snapshot = repo.getAll()

            repo.add(toAdd = mapOf(pair = 1 to listOf(element = 9)))

            assertEquals(
                expected = mapOf(pair = 1 to (8..9).toList()),
                actual = source.getAll(),
            )
            assertEquals(
                expected = source.getAll(),
                actual = repo.getAll(),
            )
            assertEquals(
                expected = initial,
                actual = snapshot,
            )
        }
    }

    /** Reversing filtered keys must keep the requested page number, count and order. */
    @Test
    fun R25ReverseFilterReturnsFirstPage() = runTest {
        checkFullCaches { _, repo ->
            repo.set(
                toSet = (1..4).associateWith {
                    listOf(element = 7)
                },
            )
            repo.getAll()

            assertEquals(
                expected = PaginationResult(
                    page = 0,
                    size = 2,
                    results = (4 downTo 3).toList(),
                    objectsNumber = 4L,
                ),
                actual = repo.keys(
                    v = 7,
                    pagination = FirstPagePagination(size = 2),
                    reversed = true,
                ),
            )
        }
    }
}
