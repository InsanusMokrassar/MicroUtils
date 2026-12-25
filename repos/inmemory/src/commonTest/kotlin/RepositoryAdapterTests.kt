package full

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.defaultPaginationPageSize
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.add
import dev.inmo.micro_utils.repos.pagination.getAll as allPairs
import dev.inmo.micro_utils.repos.set
import dev.inmo.micro_utils.repos.transforms.kv.asKeyValueRepo
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Compare list-valued KV entries and individual pairs exposed by the two adapters. */
class RepositoryAdapterTests {
    /** Build the one-to-many view over a fresh KV store. */
    private fun pairs() = MapKeyValueRepo<String, List<Int>>().asKeyValuesRepo()

    /** Stored empty lists still contribute keys on every page even when the value count is zero. */
    @Test
    fun pageStoredEmptyListsAndFilterByValue() = runTest {
        val entries = (0..defaultPaginationPageSize).associateWith {
            emptyList<Int>()
        }
        val source = MapKeyValueRepo(map = entries.toMutableMap())
        val view = source.asKeyValuesRepo()
        assertEquals(
            expected = 0L,
            actual = view.count()
        )
        assertEquals(
            expected = entries.toList(),
            actual = view.allPairs {
                keys(pagination = it)
            }
        )

        val values = listOf(
            1,
            1
        )
        source.set(
            k = 0,
            v = values
        )
        assertEquals(
            expected = listOf(element = 0 to listOf(element = 1)),
            actual = view.allPairs {
                keys(
                    v = 1,
                    pagination = it
                )
            }
        )
    }

    /** R01. Clearing whole keys must leave the non-matching list intact. */
    @Test
    fun R01ClearMatchingLists() = runTest {
        val repo = pairs()
        repo.add(
            "a" to (1..2).toList(),
            "b" to listOf(element = 1),
            "c" to listOf(element = 2)
        )
        repo.clearWithValue(v = 1)

        assertEquals(
            expected = mapOf(pair = "c" to listOf(element = 2)),
            actual = repo.getAll()
        )
    }

    /** R02. Replace equal-length lists, including a permutation and an empty replacement. */
    @Test
    fun R02ReplaceListsOfEqualLength() = runTest {
        val repo = pairs()
        repo.add(
            k = "a",
            v = (1..2).toList()
        )

        for (values in listOf(
            (2..3).toList(),
            (3 downTo 2).toList(),
            emptyList()
        )) {
            repo.set(
                k = "a",
                v = values
            )
            assertEquals(
                expected = values,
                actual = repo.getAll(k = "a")
            )
        }
    }

    /** A stale lookup can neither supply a prefix for a replacement nor hide a changed list. */
    @Test
    fun replaceListsWithStaleReads() = runTest {
        val previous = listOf(element = 1)
        val source = MapKeyValueRepo<String, List<Int>>()
        source.set(
            "a" to previous,
            "b" to listOf(element = 2)
        )
        var stale = true
        val repo = object : KeyValueRepo<String, List<Int>> by source {
            /** Simulates seeing the last cached list even after the backing key is cleared. */
            override suspend fun get(k: String): List<Int>? = if (stale) previous else source.get(k = k)
        }.asKeyValuesRepo()
        val expected = mapOf(
            "a" to previous + 3,
            "b" to previous
        )

        repo.set(toSet = expected)
        stale = false

        assertEquals(
            expected = expected,
            actual = source.getAll()
        )
        assertEquals(
            expected = expected,
            actual = repo.getAll()
        )
    }

    /** Failure to convert the second list leaves both assignments and pending deletions untouched. */
    @Test
    fun convertAllReplacementsBeforeWriting() = runTest {
        val initial = mapOf(
            "a" to listOf(element = 1),
            "b" to listOf(element = 2),
            "c" to listOf(element = 3)
        )
        val source = MapKeyValueRepo(map = initial.toMutableMap())
        val repo = source.asKeyValuesRepo { values ->
            check(value = values.single() != 5)
            values
        }

        assertFailsWith<IllegalStateException> {
            repo.set(
                "a" to listOf(element = 4),
                "b" to listOf(element = 5),
                "c" to emptyList()
            )
        }
        assertEquals(
            expected = initial,
            actual = source.getAll()
        )
    }

    /** Report each assigned value once in stored order even if deletion fails. */
    @Test
    fun reportReplacementsWhenDeletionFails() = runTest {
        val source = MapKeyValueRepo<String, List<Int>>()
        val previous = listOf(element = 1)
        source.set(
            "a" to previous,
            "b" to previous
        )
        val repo = object : KeyValueRepo<String, List<Int>> by source {
            /** Rejects the deletion part of a mixed batch. */
            override suspend fun unset(toUnset: List<String>) {
                error(message = "Deletion failed")
            }
        }.asKeyValuesRepo()
        val added = mutableListOf<Pair<String, Int>>()
        val listener = launch(
            context = Dispatchers.Unconfined,
            start = CoroutineStart.UNDISPATCHED
        ) {
            repo.onNewValue.toList(destination = added)
        }
        val replacement = listOf(
            2,
            1,
            2
        )

        assertFailsWith<IllegalStateException> {
            repo.set(
                "a" to replacement,
                "b" to emptyList()
            )
        }
        listener.cancelAndJoin()

        assertEquals(
            expected = replacement.distinct(),
            actual = source.get(k = "a")
        )
        assertEquals(
            expected = previous,
            actual = source.get(k = "b")
        )
        assertEquals(
            expected = replacement.distinct().map {
                "a" to it
            },
            actual = added
        )
    }

    /** R03. Lookup and deletion compare the complete ordered list. */
    @Test
    fun R03DeleteOnlyAnExactListMatch() = runTest {
        val target = (1..2).toList()
        val retained = mapOf(
            "reversed" to target.reversed(),
            "longer" to target + 3
        )
        val source = MapKeyValuesRepo(
            map = (retained + ("match" to target)).mapValues {
                it.value.toMutableList()
            }.toMutableMap()
        )
        val repo = source.asKeyValueRepo()

        val matches = repo.keys(
            v = target,
            pagination = FirstPagePagination(size = 10)
        )
        assertEquals(
            expected = listOf(element = "match"),
            actual = matches.results
        )
        repo.unsetWithValues(toUnset = listOf(element = target))
        assertEquals(
            expected = retained,
            actual = source.getAll()
        )
    }

    /** R11. Deleting one batch must not move the next batch past the requested offset. */
    @Test
    fun R11UnsetConsumesEveryBatch() = runTest {
        val source = MapKeyValuesRepo<Int, Int>()
        val target = listOf(element = 7)
        val repo = source.asKeyValueRepo()
        for (size in listOf(
            5,
            6,
            11
        )) {
            source.add(
                toAdd = (1..size).associateWith {
                    target
                }
            )
            repo.unsetWithValues(toUnset = listOf(element = target))
            assertTrue(actual = source.getAll().isEmpty())
        }
    }

    /** R16. A later write cannot change an earlier map or list snapshot. */
    @Test
    fun R16SnapshotsRemainIndependent() = runTest {
        val source = MapKeyValuesRepo<String, Int>()
        val original = (1..2).toList()
        source.add(
            k = "a",
            v = original
        )
        val previousMap = source.getAll()
        val previousValues = source.getAll(k = "a")
        source.add(
            k = "a",
            v = listOf(element = 3)
        )

        assertEquals(
            expected = original,
            actual = previousValues
        )
        assertEquals(
            expected = original,
            actual = previousMap["a"]
        )
    }

    /** R22. The same value under different keys counts once per key. */
    @Test
    fun R22CountPairsAcrossKeys() = runTest {
        val source = MapKeyValueRepo<String, List<Int>>()
        source.set(
            "a" to (1..3).toList(),
            "b" to (1..2).toList(),
            "empty" to emptyList()
        )
        val repo = source.asKeyValuesRepo()
        assertEquals(
            expected = 5L,
            actual = repo.count()
        )
    }

    /** R23. The KV view distinguishes a legacy empty list from a missing key. */
    @Test
    fun R23AbsentKeyReturnsNull() = runTest {
        val source = MapKeyValuesRepo<String, Int>(map = mutableMapOf("empty" to mutableListOf()))
        val repo = source.asKeyValueRepo()

        assertNull(actual = repo.get(k = "absent"))
        assertEquals(
            expected = emptyList(),
            actual = repo.get(k = "empty")
        )
    }

    /** R34. Observe actual removals when a request mixes existing and absent values. */
    @Test
    fun R34OnlyStoredValuesProduceRemovalEvents() = runTest {
        for (repo in listOf<KeyValuesRepo<String, Int>>(
            MapKeyValuesRepo(),
            pairs()
        )) {
            repo.add(toAdd = mapOf(pair = "a" to (1..2).toList()))
            val removed = mutableListOf<Pair<String, Int>>()
            val listener = launch(
                context = Dispatchers.Unconfined,
                start = CoroutineStart.UNDISPATCHED
            ) {
                repo.onValueRemoved.toList(destination = removed)
            }

            repo.remove(
                toRemove = mapOf(
                    "a" to (2..3).toList(),
                    "missing" to listOf(element = 3)
                )
            )
            listener.cancelAndJoin()
            assertEquals(
                expected = listOf(element = "a" to 2),
                actual = removed
            )
        }
    }

    /** R42. Both views store and report a repeated addition only once. */
    @Test
    fun R42RepeatedValuesAndNotifications() = runTest {
        for (repo in listOf<KeyValuesRepo<String, Int>>(
            MapKeyValuesRepo(),
            pairs()
        )) {
            val added = mutableListOf<Pair<String, Int>>()
            val listener = launch(
                context = Dispatchers.Unconfined,
                start = CoroutineStart.UNDISPATCHED
            ) {
                repo.onNewValue.toList(destination = added)
            }
            repo.add(
                k = "a",
                v = listOf(
                    1,
                    1
                )
            )
            repo.add(
                k = "a",
                v = listOf(element = 1)
            )
            listener.cancelAndJoin()
            assertEquals(
                expected = listOf(element = "a" to 1),
                actual = added
            )
            assertEquals(
                expected = 1L,
                actual = repo.count(k = "a")
            )
            repo.set(
                k = "a",
                v = emptyList()
            )
            assertFalse(actual = repo.contains(k = "a"))
        }
    }

    /** R42. An explicit Set backend can only report additions actually present in the backing set. */
    @Test
    fun R42SetBackendReportsOnlyRetainedValues() = runTest {
        val repo = MapKeyValueRepo<String, Set<Int>>().asKeyValuesRepo()
        val added = mutableListOf<Pair<String, Int>>()
        val listener = launch(context = Dispatchers.Unconfined) {
            repo.onNewValue.toList(destination = added)
        }
        repeat(times = 2) {
            repo.add(
                k = "key",
                v = listOf(
                    1,
                    1
                )
            )
        }
        listener.cancelAndJoin()
        assertEquals(
            expected = listOf(element = "key" to 1),
            actual = added
        )
        assertEquals(
            expected = listOf(element = 1),
            actual = repo.getAll(k = "key")
        )
    }

    /** Legacy duplicates are collapsed before counting, reversing, paging and appending. */
    @Test
    fun preloadedValuesKeepTheirFirstPositions() = runTest {
        val initial = listOf(
            2,
            1,
            2
        )
        val map = mutableMapOf("a" to initial.toMutableList())
        val source = MapKeyValueRepo(map = mutableMapOf("a" to initial))
        for (repo in listOf(
            MapKeyValuesRepo(map = map),
            source.asKeyValuesRepo()
        )) {
            assertEquals(
                expected = 2L,
                actual = repo.count()
            )
            assertEquals(
                expected = 2L,
                actual = repo.count(k = "a")
            )
            assertEquals(
                expected = listOf(
                    1,
                    2
                ),
                actual = repo.getAll(reverseLists = true)["a"]
            )
            val page = repo.get(
                k = "a",
                pagination = FirstPagePagination(size = 1),
                reversed = true
            )
            assertEquals(
                expected = 2L,
                actual = page.objectsNumber
            )
            assertEquals(
                expected = listOf(element = 1),
                actual = page.results
            )
            repo.add(
                k = "a",
                v = initial + 3
            )
        }
        val expected = listOf(
            2,
            1,
            3
        )
        assertEquals(
            expected = expected,
            actual = map["a"]?.toList()
        )
        assertEquals(
            expected = expected,
            actual = source.get(k = "a")
        )
    }

    /** R42. Both removal paths discard all matches in preloaded lists. */
    @Test
    fun R42RemoveEveryStoredOccurrence() = runTest {
        val duplicates = listOf(
            1,
            1,
            2
        )
        val initial = mapOf(
            "a" to duplicates,
            "b" to listOf(element = 1),
            "c" to duplicates
        )
        val memory = MapKeyValuesRepo(
            map = initial.mapValues {
                it.value.toMutableList()
            }.toMutableMap()
        )
        val adapter = MapKeyValueRepo(map = initial.toMutableMap()).asKeyValuesRepo()
        for (repo in listOf(
            memory,
            adapter
        )) {
            repo.remove(toRemove = mapOf(pair = "c" to listOf(element = 1)))
            assertEquals(
                expected = listOf(element = 2),
                actual = repo.getAll(k = "c")
            )
            repo.removeWithValue(v = 1)
            assertEquals(
                expected = listOf(element = 2),
                actual = repo.getAll(k = "a")
            )
            assertFalse(actual = repo.contains(k = "b"))
        }
    }
}
