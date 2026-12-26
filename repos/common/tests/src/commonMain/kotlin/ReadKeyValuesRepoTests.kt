package dev.inmo.micro_utils.repos.common.tests

import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Checks ordered lists and distinct keys through the read interface alone.
 *
 * @param repo Reader under test, initially empty for each scenario.
 * @param seed Loads examples into the same storage before the reader is queried.
 */
class ReadKeyValuesRepoTests(
    private val repo: ReadKeyValuesRepo<String, String>,
    private val seed: suspend (Map<String, List<String>>) -> Unit
) {
    /** The first key spans two single-value pages. The second has an independent list. */
    private val entries = mapOf(
        "first" to listOf(
            "one",
            "two"
        ),
        "second" to listOf(element = "three")
    )

    /** Check membership and uniqueness before using the reader's own key order as the reference. */
    private suspend fun checkKeyPages(
        expected: Set<String>,
        request: suspend (Pagination, Boolean) -> PaginationResult<String>
    ) {
        val pagination = Pagination(
            page = 0,
            size = expected.size + 1
        )
        val keys = request(
            pagination,
            false
        )
        assertPage(
            pagination = pagination,
            total = expected.size.toLong(),
            expected = expected.sorted(),
            actual = keys.copy(results = keys.results.sorted())
        )
        assertPages(
            expected = keys.results,
            request = request
        )
    }

    /** Page positions follow the stored list even when the request starts at the other end. */
    suspend fun getsValuesForKeyByPagination() {
        seed(entries)
        assertPages(expected = entries.getValue(key = "first")) { pagination, reversed ->
            repo.get(
                k = "first",
                pagination = pagination,
                reversed = reversed
            )
        }
    }

    /** Each key occupies one position irrespective of its list length. */
    suspend fun getsKeysByPagination() {
        seed(entries)
        checkKeyPages(
            expected = entries.keys,
            request = repo::keys
        )
    }

    /** Repeated matches under one key contribute exactly one key before paging. */
    suspend fun getsKeysMatchingValue() {
        seed(
            mapOf(
                "first" to listOf(
                    "match",
                    "one",
                    "match"
                ),
                "second" to listOf(element = "other"),
                "third" to listOf(element = "match")
            )
        )
        checkKeyPages(
            expected = setOf(
                "first",
                "third"
            )
        ) { pagination, reversed ->
            repo.keys(
                v = "match",
                pagination = pagination,
                reversed = reversed
            )
        }
    }

    /** A missing list and an unmatched filter both retain the requested noninitial window. */
    suspend fun emptyPagesPreserveRequestedWindow() {
        seed(entries)
        val pagination = Pagination(
            page = 2,
            size = 3
        )
        assertPage(
            pagination = pagination,
            total = 0L,
            expected = emptyList(),
            actual = repo.get(
                k = "missing",
                pagination = pagination,
                reversed = true
            )
        )
        assertPage(
            pagination = pagination,
            total = 0L,
            expected = emptyList(),
            actual = repo.keys(
                v = "missing",
                pagination = pagination
            )
        )
    }

    /** Empty storage has no lists or keys and still reports the requested page coordinates. */
    suspend fun readsEmptyRepository() {
        val pagination = Pagination(
            page = 2,
            size = 3
        )
        assertPage(
            pagination = pagination,
            total = 0L,
            expected = emptyList(),
            actual = repo.keys(pagination = pagination)
        )
        assertTrue(actual = repo.getAll().isEmpty())
    }

    /** Check the existence of a list independently of membership of any one value. */
    suspend fun checksWhetherKeyExists() {
        seed(entries)
        assertTrue(actual = repo.contains(k = "first"))
        assertFalse(actual = repo.contains(k = "missing"))
    }

    /** A value under another key cannot satisfy the requested pair. */
    suspend fun checksWhetherKeyContainsValue() {
        seed(entries)
        assertTrue(
            actual = repo.contains(
                k = "first",
                v = "one"
            )
        )
        assertFalse(
            actual = repo.contains(
                k = "first",
                v = "three"
            )
        )
        assertFalse(
            actual = repo.contains(
                k = "missing",
                v = "one"
            )
        )
    }

    /** Repeated values count once per key and an absent key contributes zero. */
    suspend fun countsValuesByKey() {
        seed(
            mapOf(
                "first" to listOf(
                    "one",
                    "two",
                    "one"
                ),
                "second" to listOf(element = "four")
            )
        )
        assertEquals(
            expected = 2L,
            actual = repo.count(k = "first")
        )
        assertEquals(
            expected = 1L,
            actual = repo.count(k = "second")
        )
        assertEquals(
            expected = 0L,
            actual = repo.count(k = "missing")
        )
    }

    /** The repository count is the sum of list lengths before and after seeding. */
    suspend fun countsAllKeyValuePairs() {
        assertEquals(
            expected = 0L,
            actual = repo.count()
        )
        seed(
            mapOf(
                "first" to listOf(
                    "one",
                    "two",
                    "one"
                ),
                "second" to listOf(element = "one")
            )
        )
        assertEquals(
            expected = 3L,
            actual = repo.count()
        )
    }

    /** Whole-list reads keep order and return an empty list on a miss. */
    suspend fun getsAllValuesForKey() {
        seed(entries)
        val first = entries.getValue(key = "first")
        assertEquals(
            expected = first,
            actual = repo.getAll(k = "first")
        )
        assertEquals(
            expected = first.reversed(),
            actual = repo.getAll(
                k = "first",
                reversed = true
            )
        )
        assertTrue(actual = repo.getAll(k = "missing").isEmpty())
    }

    /** Reversal acts within every list and leaves subsequent forward reads unchanged. */
    suspend fun getsAllEntries() {
        seed(entries)
        assertEquals(
            expected = entries.mapValues {
                it.value.reversed()
            },
            actual = repo.getAll(reverseLists = true)
        )
        assertEquals(
            expected = entries,
            actual = repo.getAll()
        )
    }
}
