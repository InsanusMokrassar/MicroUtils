package fallback

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.ReadMapCRUDRepo
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import dev.inmo.micro_utils.repos.cache.fallback.crud.AutoRecacheReadCRUDRepo
import dev.inmo.micro_utils.repos.cache.fallback.crud.AutoRecacheWriteCRUDRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalue.AutoRecacheReadKeyValueRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalue.AutoRecacheWriteKeyValueRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheReadKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheWriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullKeyValuesCacheRepo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tests fallback reads and write notifications between periodic cache refreshes. */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoRecacheRegressionTests {
    /** Simulate a failing source without changing the most recent cache snapshot. */
    private fun offlineWhen(offline: () -> Boolean) = object : ActionWrapper {
        /** Avoid executing [block] during the simulated outage. */
        override suspend fun <T> wrap(block: suspend () -> T): Result<T> = if (offline()) {
            Result.failure(exception = IllegalStateException("Source unavailable"))
        } else {
            Result.success(value = block())
        }
    }

    /** An outdated fallback matches the wrong key while the outer cache still has the original lists. */
    private suspend fun TestScope.checkClearDuringReadOutage(
        wrap: (KeyValuesRepo<Int, Int>, KeyValueRepo<Int, List<Int>>) -> KeyValuesRepo<Int, Int>,
    ) {
        val source = MapKeyValuesRepo<Int, Int>()
        val retained = mapOf(pair = 1 to listOf(element = 2))
        source.set(toSet = retained + (3 to (1..2).toList()))
        val outerCache = MapKeyValueRepo(map = source.getAll().toMutableMap())
        val cache = MapKeyValueRepo<Int, List<Int>>()
        var offline = false
        val repo = AutoRecacheKeyValuesRepo(
            kvsRepo = source,
            scope = backgroundScope,
            kvCache = cache,
            actionWrapper = offlineWhen {
                offline
            },
        )
        repo.autoUpdateJob.cancel()
        val wrapper = wrap(repo, outerCache)
        assertEquals(
            expected = source.getAll(),
            actual = wrapper.getAll(),
        )
        cache.clear()
        cache.set(toSet = mapOf(pair = 1 to listOf(element = 1)))
        offline = true

        wrapper.clearWithValue(v = 1)
        runCurrent()

        assertEquals(
            expected = retained,
            actual = source.getAll(),
        )
        assertFalse(actual = cache.contains(key = 1))
        if (wrapper !== repo) {
            assertEquals(
                expected = retained,
                actual = wrapper.getAll(),
            )
        }
    }

    /** A stale fallback match cannot select a source key for deletion when reads fail. */
    @Test
    fun clearWithValueUsesSourceMatchesDuringReadOutage() = runTest {
        checkClearDuringReadOutage { repo, _ ->
            repo
        }
    }

    /** Full must delegate the deletion and keep unrelated cached lists during an outage. */
    @Test
    fun fullClearsSourceMatchesDuringReadOutage() = runTest {
        checkClearDuringReadOutage { repo, cache ->
            FullKeyValuesCacheRepo(
                kvsRepo = repo,
                kvCache = cache,
                scope = backgroundScope,
                skipStartInvalidate = true,
            )
        }
    }

    /** DirectFull must preserve unrelated lists even if the fallback has no copy of them. */
    @Test
    fun directFullClearsSourceMatchesDuringReadOutage() = runTest {
        checkClearDuringReadOutage { repo, cache ->
            DirectFullKeyValuesCacheRepo(
                kvsRepo = repo,
                kvCache = cache,
                scope = backgroundScope,
                skipStartInvalidate = true,
            )
        }
    }

    /** Filter six cached keys before paging. Bound the reads in case a page is requested indefinitely. */
    @Test
    fun R10FallbackPagesMatchingKeysInOrder() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        val data = (1..6).associateWith {
            listOf(element = it % 2)
        }
        source.set(toSet = data)
        val cache = MapKeyValueRepo<Int, List<Int>>()
        var reads = 0
        val bounded = object : KeyValueRepo<Int, List<Int>> by cache {
            /** Allow at most one read per key for each of the three requests. */
            override suspend fun keys(
                pagination: Pagination,
                reversed: Boolean,
            ): PaginationResult<Int> {
                check(value = ++reads <= 3 * data.size) {
                    "Repeated cache page ${pagination.page}"
                }
                return cache.keys(
                    pagination = pagination,
                    reversed = reversed,
                )
            }
        }
        val repo = AutoRecacheReadKeyValuesRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = bounded,
            actionWrapper = offlineWhen {
                true
            },
        )
        runCurrent()

        suspend fun checkPage(
            page: Int,
            key: Int,
            reversed: Boolean = false,
        ) {
            val expected = PaginationResult(
                page = page,
                size = 1,
                results = listOf(element = key),
                objectsNumber = 3L,
            )
            assertEquals(
                expected = expected,
                actual = repo.keys(
                    v = 0,
                    pagination = expected,
                    reversed = reversed,
                ),
            )
        }

        checkPage(
            page = 0,
            key = 2,
        )
        checkPage(
            page = 1,
            key = 4,
        )
        checkPage(
            page = 0,
            key = 6,
            reversed = true,
        )
    }

    /** A successful KV lookup of a deleted key must supersede a cached value. */
    @Test
    fun R19SuccessfulKvMissOverridesFallback() = runTest {
        val source = MapKeyValueRepo(map = mutableMapOf(1 to 1))
        val cache = MapKeyValueRepo<Int, Int>()
        val repo = AutoRecacheReadKeyValueRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = cache,
            idGetter = {
                it
            },
        )
        runCurrent()
        source.unset(toUnset = listOf(element = 1))

        assertFalse(actual = repo.contains(key = 1))
        assertNull(actual = repo.get(k = 1))
        assertFalse(actual = cache.contains(key = 1))
    }

    /** A successful CRUD lookup of a deleted ID must supersede a cached object. */
    @Test
    fun R19SuccessfulCrudMissOverridesFallback() = runTest {
        val records = mutableMapOf(1 to 1)
        val cache = MapKeyValueRepo<Int, Int>()
        val repo = AutoRecacheReadCRUDRepo(
            originalRepo = ReadMapCRUDRepo(map = records),
            scope = backgroundScope,
            kvCache = cache,
            idGetter = {
                it
            },
        )
        runCurrent()
        records.clear()

        assertFalse(actual = repo.contains(id = 1))
        assertNull(actual = repo.getById(id = 1))
        assertFalse(actual = cache.contains(key = 1))
    }

    /** Positive and negative lookups must leave accurate membership for the next outage. */
    @Test
    fun R20ContainsKeepsFallbackMembershipAccurate() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        source.set(toSet = mapOf(pair = 1 to (7..8).toList()))
        val cache = MapKeyValueRepo<Int, List<Int>>()
        var offline = false
        val repo = AutoRecacheReadKeyValuesRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = cache,
            actionWrapper = offlineWhen {
                offline
            },
        )
        runCurrent()

        suspend fun contains(value: Int) = repo.contains(
            k = 1,
            v = value,
        )

        assertFalse(actual = contains(value = 42))
        assertEquals(
            expected = (7..8).toList(),
            actual = cache.get(k = 1),
        )

        source.set(toSet = mapOf(pair = 1 to (8..9).toList()))
        assertTrue(actual = contains(value = 9))
        assertFalse(actual = contains(value = 7))
        offline = true

        assertFalse(actual = contains(value = 42))
        assertFalse(actual = contains(value = 7))
        assertTrue(actual = contains(value = 9))
        assertEquals(
            expected = (8..9).toList(),
            actual = cache.get(k = 1),
        )
    }

    /** R42. Reading partial pages must preserve the full list of distinct values during an outage. */
    @Test
    fun R42PageReadsPreserveUniqueValuesOffline() = runTest {
        val values = listOf(
            1,
            2,
            2,
            3,
        )
        val source = MapKeyValuesRepo<Int, Int>()
        source.set(toSet = mapOf(pair = 1 to values))
        var offline = false
        val repo = AutoRecacheReadKeyValuesRepo(
            originalRepo = source,
            scope = backgroundScope,
            actionWrapper = offlineWhen {
                offline
            },
        )
        runCurrent()

        repeat(times = 2) {
            repo.get(
                k = 1,
                pagination = FirstPagePagination(size = 2),
                reversed = true,
            )
        }
        offline = true
        assertEquals(
            expected = (1..3).toList(),
            actual = repo.getAll(k = 1),
        )
        assertEquals(
            expected = 3L,
            actual = repo.count(k = 1),
        )
    }

    /** Older entries with repeated values must provide consistent lists, counts and pages offline. */
    @Test
    fun offlineReadsDeduplicatePreloadedListsBeforePaging() = runTest {
        val repeated = listOf(
            7,
            8,
            7,
        )
        val cache = MapKeyValueRepo(map = mutableMapOf(1 to repeated))
        val repo = AutoRecacheReadKeyValuesRepo(
            originalRepo = MapKeyValuesRepo<Int, Int>(),
            scope = backgroundScope,
            kvCache = cache,
            actionWrapper = offlineWhen {
                true
            },
        )
        repo.autoUpdateJob.cancel()

        assertEquals(
            expected = (7..8).toList(),
            actual = repo.getAll(k = 1),
        )
        assertEquals(
            expected = 2L,
            actual = repo.count(k = 1),
        )
        assertEquals(
            expected = 2L,
            actual = repo.count(),
        )
        assertEquals(
            expected = PaginationResult(
                page = 0,
                size = 1,
                results = listOf(element = 8),
                objectsNumber = 2L,
            ),
            actual = repo.get(
                k = 1,
                pagination = FirstPagePagination(size = 1),
                reversed = true,
            ),
        )
    }

    /** When the source fails, the last cached value starts the first reverse page. */
    @Test
    fun R25FallbackReversesValuesBeforePaging() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        source.set(toSet = mapOf(pair = 1 to (1..5).toList()))
        val repo = AutoRecacheReadKeyValuesRepo(
            originalRepo = source,
            scope = backgroundScope,
            actionWrapper = offlineWhen {
                true
            },
        )
        runCurrent()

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

    /** R42. A cold append retains earlier values in place and adds only the new ones. */
    @Test
    fun R42ColdAppendKeepsPriorValues() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        val cache = MapKeyValueRepo<Int, List<Int>>()
        source.add(toAdd = mapOf(pair = 1 to (6..7).toList()))
        val values = mapOf(
            pair = 1 to listOf(
                7,
                8,
                8,
            ),
        )
        val writer = AutoRecacheWriteKeyValuesRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = cache,
        )

        writer.add(toAdd = values)
        runCurrent()
        assertEquals(
            expected = (6..8).toList(),
            actual = cache.get(k = 1),
        )
    }

    /** A failed source reload must merge the append into the fallback once per distinct value. */
    @Test
    fun appendDeduplicatesWhenConfirmationFails() = runTest {
        val data = MapKeyValuesRepo<Int, Int>()
        data.set(toSet = mapOf(pair = 1 to (6..7).toList()))
        val cache = MapKeyValueRepo(map = data.getAll().toMutableMap())
        val source = object : KeyValuesRepo<Int, Int> by data {
            /** Allow the write to succeed but prevent a readback of its final list. */
            override suspend fun getAll(
                k: Int,
                reversed: Boolean,
            ): List<Int> = error(message = "Offline")
        }
        val writer = AutoRecacheWriteKeyValuesRepo(
            originalRepo = source,
            scope = backgroundScope,
            kvCache = cache,
            observeChanges = false,
        )

        writer.add(
            toAdd = mapOf(
                pair = 1 to listOf(
                    7,
                    8,
                    8,
                ),
            ),
        )

        assertEquals(
            expected = (6..8).toList(),
            actual = cache.get(k = 1),
        )
    }

    /** R35. Recreating a KVs entry allows a second clear notification for the same key. */
    @Test
    fun R35RecreatedListEmitsBothClears() = runTest {
        val repo = AutoRecacheWriteKeyValuesRepo(
            originalRepo = MapKeyValuesRepo<Int, Int>(),
            scope = backgroundScope,
            kvCache = MapKeyValueRepo(),
        )
        val cleared = mutableListOf<Int>()
        repo.onDataCleared.onEach {
            cleared.add(element = it)
        }.launchIn(scope = backgroundScope)
        runCurrent()

        repeat(times = 2) {
            repo.set(toSet = mapOf(pair = 1 to listOf(element = 7)))
            repo.clear(k = 1)
        }
        runCurrent()
        assertEquals(
            expected = listOf(
                1,
                1,
            ),
            actual = cleared,
        )
    }

    /** Every creation and deletion of the same record must reach public CRUD subscribers. */
    @Test
    fun R35RecreatedObjectEmitsBothCycles() = runTest {
        val repo = AutoRecacheWriteCRUDRepo(
            originalRepo = MapCRUDRepo<Int, Int, Int>(
                updateCallback = { value, _, _ ->
                    value
                },
                createCallback = {
                    it to it
                },
            ),
            scope = backgroundScope,
            idGetter = {
                it
            },
        )
        val creations = mutableListOf<Int>()
        val deletions = mutableListOf<Int>()
        repo.newObjectsFlow.onEach {
            creations.add(element = it)
        }.launchIn(scope = backgroundScope)
        repo.deletedObjectsIdsFlow.onEach {
            deletions.add(element = it)
        }.launchIn(scope = backgroundScope)
        runCurrent()

        repeat(times = 2) {
            repo.create(values = listOf(element = 7))
            repo.deleteById(ids = listOf(element = 7))
        }
        runCurrent()

        val expected = List(size = 2) {
            7
        }
        assertEquals(
            expected = expected,
            actual = creations,
        )
        assertEquals(
            expected = expected,
            actual = deletions,
        )
    }

    /** Recreating an identical pair must allow subscribers to observe both write and removal cycles. */
    @Test
    fun R35RecreatedKeyEmitsBothRemovals() = runTest {
        val repo = AutoRecacheWriteKeyValueRepo(
            originalRepo = MapKeyValueRepo<Int, Int>(),
            scope = backgroundScope,
        )
        val removals = mutableListOf<Int>()
        val writes = mutableListOf<Pair<Int, Int>>()
        repo.onValueRemoved.onEach {
            removals += it
        }.launchIn(scope = backgroundScope)
        repo.onNewValue.onEach {
            writes += it
        }.launchIn(scope = backgroundScope)
        runCurrent()

        repeat(times = 2) {
            repo.set(toSet = mapOf(pair = 1 to 7))
            repo.unset(toUnset = listOf(element = 1))
        }
        runCurrent()

        assertEquals(
            expected = List(size = 2) {
                1
            },
            actual = removals,
        )
        assertEquals(
            expected = List(size = 2) {
                1 to 7
            },
            actual = writes,
        )
    }
}
