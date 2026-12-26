package full

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.ReadMapCRUDRepo
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.full.FullCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullReadCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullReadKeyValueCacheRepo
import dev.inmo.micro_utils.repos.transforms.kv.asKeyValueRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertSame

/** Exercise the transition from a partial cache to a complete snapshot. */
@OptIn(ExperimentalCoroutinesApi::class)
class FullSnapshotTests {
    /** One entry per page makes an order change at the first page boundary visible. */
    private val first = FirstPagePagination(size = 1)

    /** The next page must contain the other key. */
    private val second = Pagination(
        page = 1,
        size = 1,
    )

    /** Hold the source response until a write and its notifications have finished. */
    private suspend fun TestScope.writeDuringLoad(
        release: CompletableDeferred<Unit>,
        read: suspend () -> Unit,
        write: suspend () -> Unit,
    ) {
        val pending = async {
            read()
        }
        runCurrent()
        assertFalse(actual = pending.isCompleted)
        write()
        runCurrent()
        release.complete(value = Unit)
        pending.await()
        runCurrent()
    }

    /** A creation through the CRUD write delegate must survive a delayed empty snapshot. */
    @Test
    fun crudCreationSurvivesDelayedSnapshot() = runTest {
        val data = MapCRUDRepo<Int, Int, Int>(
            updateCallback = { value, _, _ ->
                value
            },
            createCallback = {
                it to it
            },
        )
        val release = CompletableDeferred<Unit>()
        val source = object : CRUDRepo<Int, Int, Int> by data {
            /** Pause after copying the map, outside the source lock. */
            override suspend fun getAll() = data.getAll().also {
                release.await()
            }
        }
        val repo = FullCRUDCacheRepo(
            crudRepo = source,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
            idGetter = {
                it
            },
        )

        writeDuringLoad(
            release = release,
            read = {
                repo.getAll()
            },
        ) {
            repo.create(values = listOf(element = 1))
        }

        assertEquals(
            expected = data.getAll(),
            actual = repo.getAll(),
        )
        assertEquals(
            expected = 1L,
            actual = repo.count(),
        )
        assertEquals(
            expected = data.getIdsByPagination(pagination = first),
            actual = repo.getIdsByPagination(pagination = first),
        )
    }

    /** The delayed map has the same size and keys as the new one but an older value. */
    @Test
    fun kvReplacementSurvivesDelayedSnapshot() = runTest {
        val data = MapKeyValueRepo(map = mutableMapOf(1 to 2))
        val release = CompletableDeferred<Unit>()
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Hold the previous value while a replacement is stored. */
            override suspend fun getAll() = data.getAll().also {
                release.await()
            }
        }
        val repo = FullKeyValueCacheRepo(
            kvRepo = source,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
        )

        writeDuringLoad(
            release = release,
            read = {
                repo.getAll()
            },
        ) {
            repo.set(toSet = mapOf(pair = 1 to 3))
        }

        assertEquals(
            expected = 3,
            actual = repo.get(k = 1),
        )
        assertEquals(
            expected = data.getAll(),
            actual = repo.getAll(),
        )
        assertEquals(
            expected = data.values(pagination = first),
            actual = repo.values(pagination = first),
        )
    }

    /** A failed confirmation must still invalidate an older copy waiting to be installed. */
    @Test
    fun failedConfirmationRejectsDelayedSnapshot() = runTest {
        val data = MapKeyValueRepo<Int, Int>()
        val release = CompletableDeferred<Unit>()
        val failure = IllegalStateException("confirmation failed")
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Let the write succeed without a subsequent single-key confirmation. */
            override suspend fun get(k: Int): Int? = throw failure

            /** Capture the empty map before inserting the key. */
            override suspend fun getAll() = data.getAll().also {
                release.await()
            }
        }
        val repo = FullKeyValueCacheRepo(
            kvRepo = source,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
        )

        writeDuringLoad(
            release = release,
            read = {
                assertEquals(
                    expected = mapOf(pair = 1 to 10),
                    actual = repo.getAll(),
                )
            },
        ) {
            assertSame(
                expected = failure,
                actual = assertFails {
                    repo.set(toSet = mapOf(pair = 1 to 10))
                },
            )
        }

        assertEquals(
            expected = 10,
            actual = repo.get(k = 1),
        )
    }

    /** Force the source response to arrive after the write and its notifications. */
    private suspend fun TestScope.checkListCreationDuringLoad(
        load: suspend FullKeyValuesCacheRepo<Int, Int>.() -> Unit,
    ) {
        val data = MapKeyValuesRepo<Int, Int>()
        val release = CompletableDeferred<Unit>()
        val source = object : KeyValuesRepo<Int, Int> by data {
            /** Return the map as it was before the concurrent write. */
            override suspend fun getAll(reverseLists: Boolean) = data.getAll(reverseLists = reverseLists).also {
                release.await()
            }
        }
        val repo = FullKeyValuesCacheRepo(
            kvsRepo = source,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
        )

        writeDuringLoad(
            release = release,
            read = {
                repo.load()
            },
        ) {
            repo.set(toSet = mapOf(pair = 1 to listOf(element = 1)))
        }

        assertEquals(
            expected = data.getAll(),
            actual = repo.getAll(),
        )
        assertEquals(
            expected = data.keys(pagination = first),
            actual = repo.keys(pagination = first),
        )
        assertEquals(
            expected = 1L,
            actual = repo.count(),
        )
    }

    /** A new list must remain visible even after its last notification has been processed. */
    @Test
    fun listCreationSurvivesDelayedSnapshot() = runTest {
        checkListCreationDuringLoad {
            getAll()
        }
    }

    /** A manual refresh must allow writes during loading and retry with their new revision. */
    @OptIn(OverrideRequireManualInvalidation::class)
    @Test
    fun listCreationSurvivesDelayedInvalidation() = runTest {
        checkListCreationDuringLoad {
            invalidate()
        }
    }

    /** ID and object pages must agree even when the source inserts IDs in descending order. */
    @Test
    fun crudPagesUseOneOrderFromTheFirstRead() = runTest {
        val records = mapOf(
            2 to "B",
            1 to "A",
        )
        val repo = FullReadCRUDCacheRepo(
            parentRepo = ReadMapCRUDRepo(map = records),
            kvCache = MapKeyValueRepo(),
            idGetter = { record ->
                records.keys.first { id ->
                    records[id] == record
                }
            },
        )
        val pages = listOf(
            first,
            second,
        )
        val objects = pages.flatMap {
            repo.getByPagination(pagination = it).results
        }
        val ids = pages.flatMap {
            repo.getIdsByPagination(pagination = it).results
        }

        assertEquals(
            expected = records.keys,
            actual = ids.toSet(),
        )
        assertEquals(
            expected = ids.map {
                records.getValue(key = it)
            },
            actual = objects,
        )
    }

    /** Use descending insertion order and a shared value for the filtered key scan. */
    private fun lists() = MapKeyValuesRepo(
        map = mutableMapOf(
            2 to mutableListOf(
                7,
                12,
            ),
            1 to mutableListOf(
                7,
                11,
            ),
        ),
    )

    /** A cold key page must match its value page and must not repeat on the next page. */
    @Test
    fun kvKeysAndValuesUseOneOrderFromTheFirstRead() = runTest {
        val source = lists().asKeyValueRepo()
        val repo = FullReadKeyValueCacheRepo(
            parentRepo = source,
            kvCache = MapKeyValueRepo(),
        )
        val key = repo.keys(pagination = first).results.single()

        assertEquals(
            expected = source.get(k = key),
            actual = repo.values(pagination = first).results.single(),
        )
        assertEquals(
            expected = key,
            actual = repo.keys(
                pagination = second,
                reversed = true,
            ).results.single(),
        )
    }

    /** A concurrent single-key fill must not switch the first page to a temporary map's order. */
    @Test
    fun pendingPageKeepsTheConfiguredStorageOrder() = runTest {
        val data = lists().asKeyValueRepo()
        val release = CompletableDeferred<Unit>()
        val source = object : KeyValueRepo<Int, List<Int>> by data {
            /** Allow an individual cache miss to complete before the first page arrives. */
            override suspend fun getAll() = data.getAll().also {
                release.await()
            }
        }
        val repo = FullReadKeyValueCacheRepo(
            parentRepo = source,
            kvCache = MapKeyValuesRepo<Int, Int>().asKeyValueRepo(),
        )

        val pending = async {
            repo.keys(pagination = first)
        }
        runCurrent()
        repo.get(k = 2)
        release.complete(value = Unit)

        assertEquals(
            expected = listOf(
                2,
                1,
            ),
            actual = pending.await().results + repo.keys(pagination = second).results,
        )
    }

    /** Filtering and reversal must paginate the same sequence on both sides of the initial load. */
    @Test
    fun listKeyPagesUseOneOrderWithAndWithoutFilters() = runTest {
        for (filtered in listOf(
            false,
            true,
        )) {
            val repo = FullKeyValuesCacheRepo(
                kvsRepo = lists(),
                kvCache = MapKeyValueRepo(),
                scope = backgroundScope,
                skipStartInvalidate = true,
            )

            /** Both lists contain 7, so the two scans should have identical keys. */
            suspend fun key(page: Pagination): Int = if (filtered) {
                repo.keys(
                    v = 7,
                    pagination = page,
                ).results.single()
            } else {
                repo.keys(pagination = page).results.single()
            }

            val keys = listOf(
                key(page = first),
                key(page = second),
            )
            assertEquals(
                expected = (1..2).toSet(),
                actual = keys.toSet(),
            )
            assertEquals(
                expected = keys.last(),
                actual = repo.keys(
                    v = 7,
                    pagination = first,
                    reversed = true,
                ).results.single(),
            )
        }
    }
}
