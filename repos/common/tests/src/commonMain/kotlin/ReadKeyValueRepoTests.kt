package dev.inmo.micro_utils.repos.common.tests

import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Exercises lookups and pages without requiring write access on the reader.
 *
 * @param repo Reader under test.
 * @param seed Stores the supplied examples and returns their expected stored representations.
 * @param absent A value outside the sample set, suitable for an unsuccessful lookup.
 */
class ReadKeyValueRepoTests<V>(
    private val repo: ReadKeyValueRepo<String, V>,
    private val seed: suspend (Map<String, String>) -> Map<String, V>,
    private val absent: V
) {
    /** A missing lookup returns null and leaves the existing value available. */
    suspend fun getsValueByKey() {
        val entries = seed(mapOf(pair = "first" to "one"))
        assertNull(actual = repo.get(k = "missing"))
        assertEquals(
            expected = entries.getValue(key = "first"),
            actual = repo.get(k = "first")
        )
    }

    /** The same keys must be present before and after an unsuccessful membership query. */
    suspend fun checksWhetherKeyExists() {
        val entries = seed(mapOf(pair = "first" to "one"))
        assertFalse(actual = repo.contains(key = "missing"))
        assertTrue(actual = repo.contains(key = entries.keys.single()))
    }

    /** Empty and populated stores expose the complete mapping. */
    suspend fun getsAllEntries() {
        assertTrue(actual = repo.getAll().isEmpty())
        val entries = seed(
            mapOf(
                "first" to "one",
                "second" to "two"
            )
        )
        assertEquals(
            expected = entries,
            actual = repo.getAll()
        )
    }

    /** Count entries, including distinct keys assigned the same input. */
    suspend fun countsEntries() {
        assertEquals(
            expected = 0L,
            actual = repo.count()
        )
        val entries = seed(
            mapOf(
                "first" to "one",
                "second" to "one"
            )
        )
        assertEquals(
            expected = entries.size.toLong(),
            actual = repo.count()
        )
    }

    /** Three keys produce uneven pages and two potential matches for the first value. */
    private suspend fun examples(last: String = "match") = seed(
        mapOf(
            "first" to "match",
            "second" to "other",
            "third" to last
        )
    )

    /** Key pages retain the requested window when exhausted. */
    suspend fun getsKeysByPagination() {
        assertPages(
            expected = examples().keys.toList(),
            request = repo::keys
        )
    }

    /** Values follow the same ordering as keys, with one position per entry. */
    suspend fun getsValuesByPagination() {
        assertPages(
            expected = examples(last = "third value").values.toList(),
            request = repo::values
        )
    }

    /** Filter before paging. A file store can resolve equal inputs to distinct destination paths. */
    suspend fun getsKeysMatchingValue() {
        val entries = examples()
        val match = entries.getValue(key = "first")
        for (value in listOf(
            match,
            absent
        )) {
            val matches = entries.filterValues {
                it == value
            }.keys.toList()
            assertPages(
                expected = matches,
                request = { pagination, reversed ->
                    repo.keys(
                        v = value,
                        pagination = pagination,
                        reversed = reversed
                    )
                }
            )
        }
    }
}
