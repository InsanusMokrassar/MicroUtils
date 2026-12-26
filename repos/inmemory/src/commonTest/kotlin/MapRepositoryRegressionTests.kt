package full

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.emptyPaginationResult
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.ReadMapCRUDRepo
import dev.inmo.micro_utils.repos.transforms.kv.asKeyValueRepo
import dev.inmo.micro_utils.repos.transforms.kv.asReadKeyValueRepo
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/** Verify pagination, locking and notifications on the map repositories and their views. */
class MapRepositoryRegressionTests {
    /** R09. Neither paginated operation needs to acquire a second read permit. */
    @Test
    fun R09PaginationWithOneReadPermit() = runTest {
        val repo = ReadMapCRUDRepo(
            map = mapOf(pair = "k" to 42),
            locker = SmartRWLocker(readPermits = 1)
        )
        val page = FirstPagePagination(size = 1)
        withTimeout(timeMillis = 1_000L) {
            assertEquals(
                expected = 42,
                actual = repo.getByPagination(pagination = page).results.single()
            )
            assertEquals(
                expected = "k",
                actual = repo.getIdsByPagination(pagination = page).results.single()
            )
        }
    }

    /** R24. A comparable key determines the order of both pages even after unsorted insertion. */
    @Test
    fun R24KeysAndValuesShareNaturalOrder() = runTest {
        val repo = MapKeyValueRepo<Int, String>()
        repo.set(
            toSet = mapOf(
                10 to "ten",
                2 to "two",
                1 to "one"
            )
        )
        val page = FirstPagePagination(size = 2)
        assertEquals(
            expected = (1..2).toList(),
            actual = repo.keys(pagination = page).results
        )
        assertEquals(
            expected = listOf(
                "one",
                "two"
            ),
            actual = repo.values(pagination = page).results
        )
    }

    /** Check data, total and page metadata for complete, partial and out-of-range pages. */
    private suspend fun checkReverse(
        expected: List<Int>,
        read: suspend (Pagination) -> PaginationResult<Int>
    ) {
        for (size in 1..6) {
            for (index in 0..(expected.size / size + 1)) {
                val page = Pagination(
                    page = index,
                    size = size
                )
                assertEquals(
                    expected = expected.reversed().paginate(with = page),
                    actual = read(page)
                )
            }
        }
    }

    /** R25. Reverse both mapped columns and both CRUD views before splitting into pages. */
    @Test
    fun R25ReverseKeysAndValues() = runTest {
        val keys = (1..5).toList()
        val entries = keys.associateWith {
            it
        }
        val memory = MapKeyValueRepo(map = entries.toMutableMap())
        val adapter = ReadMapCRUDRepo(map = entries).asReadKeyValueRepo()
        for (repo in listOf(
            memory,
            adapter
        )) {
            checkReverse(expected = keys) {
                repo.keys(
                    pagination = it,
                    reversed = true
                )
            }
            checkReverse(expected = keys) {
                repo.values(
                    pagination = it,
                    reversed = true
                )
            }
        }
        memory.set(
            toSet = keys.associateWith {
                7
            }
        )
        checkReverse(expected = keys) {
            memory.keys(
                v = 7,
                pagination = it,
                reversed = true
            )
        }
    }

    /** R25. Check list pages and filtered keys across both adapter directions. */
    @Test
    fun R25ReverseListsAndFilteredKeys() = runTest {
        val data = (1..5).toList()
        val memory = MapKeyValuesRepo<Int, Int>()
        val adapter = MapKeyValueRepo<Int, List<Int>>().asKeyValuesRepo()
        for (repo in listOf(
            memory,
            adapter
        )) {
            repo.add(
                toAdd = data.associateWith {
                    data
                }
            )
            checkReverse(expected = data) {
                repo.get(
                    k = 1,
                    pagination = it,
                    reversed = true
                )
            }
            checkReverse(expected = data) {
                repo.keys(
                    pagination = it,
                    reversed = true
                )
            }
            checkReverse(expected = data) {
                repo.keys(
                    v = 2,
                    pagination = it,
                    reversed = true
                )
            }
            val listView = repo.asKeyValueRepo()
            checkReverse(expected = data) {
                listView.keys(
                    v = data,
                    pagination = it,
                    reversed = true
                )
            }
        }
    }

    /** R29. A missing key preserves the requested page and size. */
    @Test
    fun R29AbsentKeyKeepsPageMetadata() = runTest {
        val repo = MapKeyValuesRepo<Int, Int>()
        val page = Pagination(
            page = 2,
            size = 3
        )
        assertEquals(
            expected = emptyPaginationResult<Int>(basePagination = page),
            actual = repo.get(
                k = 1,
                pagination = page
            )
        )
    }

    /** R33. A present null value still produces a removal event. Clearing again produces none. */
    @Test
    fun R33ClearPublishesRemovedKeys() = runTest {
        val repo = MapKeyValueRepo<Int, Int?>(
            map = mutableMapOf(
                1 to null,
                2 to 2
            )
        )
        val keys = (1..2).toList()
        val removed = mutableListOf<Int>()
        val job = launch(context = Dispatchers.Unconfined) {
            repo.onValueRemoved.toList(destination = removed)
        }
        repo.clear()
        repo.clear()
        job.cancelAndJoin()

        assertEquals(
            expected = keys,
            actual = removed.sorted()
        )
    }

    /** R43. Apply both changes in order and report only the last object for each ID. */
    @Test
    fun R43RepeatedIdsReportFinalState() = runTest {
        val previous = mutableListOf<String>()
        val repo = MapCRUDRepo<String, String, String>(
            map = mutableMapOf("a" to "old"),
            updateCallback = { value, _, old ->
                previous.add(element = old)
                value
            },
            createCallback = {
                it to it
            }
        )
        val changes = listOf(
            "one",
            "two"
        )
        val events = mutableListOf<String>()
        val job = launch(context = Dispatchers.Unconfined) {
            repo.updatedObjectsFlow.toList(destination = events)
        }
        val result = repo.update(
            values = changes.map {
                "a" to it
            }
        )
        job.cancelAndJoin()

        assertEquals(
            expected = listOf(
                "old",
                "one"
            ),
            actual = previous
        )
        assertEquals(
            expected = listOf(element = "two"),
            actual = result
        )
        assertEquals(
            expected = listOf(element = "two"),
            actual = events
        )
    }
}
