package dev.inmo.micro_utils.repos.common.tests

import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.add
import dev.inmo.micro_utils.repos.remove
import dev.inmo.micro_utils.repos.set
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Checks list mutations and notifications through the write interface.
 *
 * @param repo Writer under test, initially empty for each scenario.
 * @param read Reader of the same lists used to verify completed writes.
 */
class WriteKeyValuesRepoTests(
    private val repo: WriteKeyValuesRepo<String, String>,
    private val read: ReadKeyValuesRepo<String, String>
) {
    /** R42. Repeated additions append in order and each occurrence occupies one position in a page. */
    suspend fun R42AddPreservesRepeatedValuesAndCounts() {
        val initial = listOf(
            "x",
            "y",
            "y"
        )
        val added = repo.onNewValue.recordDuring {
            repo.add(
                k = "key",
                v = initial
            )
            repo.add(
                k = "key",
                v = listOf(element = "y")
            )
        }
        val expected = initial + "y"
        assertEquals(
            expected = expected.map {
                "key" to it
            },
            actual = added.sortedBy {
                it.second
            }
        )
        assertEquals(
            expected = expected,
            actual = read.getAll(k = "key")
        )
        assertEquals(
            expected = 4L,
            actual = read.count(k = "key")
        )
        assertEquals(
            expected = 4L,
            actual = read.count()
        )

        val second = Pagination(
            page = 1,
            size = 2
        )
        assertPage(
            pagination = second,
            total = 4L,
            expected = expected.reversed().drop(n = 2),
            actual = read.get(
                k = "key",
                pagination = second,
                reversed = true
            )
        )
        assertPage(
            pagination = second,
            total = 1L,
            expected = emptyList(),
            actual = read.keys(
                v = "y",
                pagination = second
            )
        )
    }

    /** R42. Repeating a key in a batch must not drop earlier additions or removal requests. */
    suspend fun R42BatchesKeepEveryListForTheSameKey() {
        val x = "key" to listOf(element = "x")
        val y = "key" to listOf(element = "y")
        val z = "key" to listOf(element = "z")
        repo.add(
            keysAndValues = arrayOf(
                x,
                y,
                y
            )
        )
        repo.add(
            keysAndValues = listOf(
                x,
                z
            )
        )
        assertEquals(
            expected = listOf(
                "x",
                "y",
                "y",
                "x",
                "z"
            ),
            actual = read.getAll(k = "key")
        )

        repo.remove(
            keysAndValues = arrayOf(
                x,
                y
            )
        )
        assertEquals(
            expected = listOf(element = "z"),
            actual = read.getAll(k = "key")
        )
        repo.remove(
            keysAndValues = listOf(
                z,
                x
            )
        )
        assertFalse(actual = read.contains(k = "key"))
    }

    /** R42. Replacing a list can change only its multiplicity. An empty replacement deletes the key. */
    suspend fun R42SetPreservesRepeatedValuesAndEmptyDeletes() {
        val initial = listOf(
            "x",
            "y"
        )
        repo.set(
            k = "key",
            v = initial
        )
        for (values in listOf(
            initial + "y",
            initial + "x",
            initial,
            initial.reversed()
        )) {
            repo.set(
                k = "key",
                v = values
            )
            assertEquals(
                expected = values,
                actual = read.getAll(k = "key")
            )
        }

        repo.set(
            k = "key",
            v = emptyList()
        )
        assertFalse(actual = read.contains(k = "key"))
    }

    /** R42. Remove every match, preserve repeated siblings and drop keys without remaining values. */
    suspend fun R42RemoveAllOccurrencesAndKeepRepeatedSiblings() {
        val matches = listOf(
            "x",
            "x"
        )
        val siblings = listOf(
            "y",
            "y"
        )
        repo.add(
            toAdd = mapOf(
                "first" to matches + siblings,
                "second" to siblings + matches,
                "third" to matches
            )
        )
        val first = repo.onValueRemoved.recordDuring {
            repo.remove(
                k = "first",
                v = listOf(element = "x")
            )
        }
        assertEquals(
            expected = matches.map {
                "first" to it
            },
            actual = first
        )
        assertEquals(
            expected = siblings,
            actual = read.getAll(k = "first")
        )
        assertEquals(
            expected = siblings + matches,
            actual = read.getAll(k = "second")
        )
        val removed = repo.onValueRemoved.recordDuring {
            repo.removeWithValue(v = "x")
        }
        assertEquals(
            expected = listOf(
                "second" to "x",
                "second" to "x",
                "third" to "x",
                "third" to "x"
            ),
            actual = removed.sortedBy {
                it.first
            }
        )
        assertEquals(
            expected = mapOf(
                "first" to siblings,
                "second" to siblings
            ),
            actual = read.getAll()
        )
        assertFalse(actual = read.contains(k = "third"))

        repo.remove(
            k = "first",
            v = listOf(element = "y")
        )
        assertFalse(actual = read.contains(k = "first"))
    }

    /** Appending to an existing list and creating another list can share one batch. */
    suspend fun addsValuesToKeys() {
        repo.add(toAdd = mapOf(pair = "first" to listOf(element = "one")))
        repo.add(
            toAdd = mapOf(
                "first" to listOf(element = "two"),
                "second" to listOf(element = "three")
            )
        )
        assertEquals(
            expected = listOf(
                "one",
                "two"
            ),
            actual = read.getAll(k = "first")
        )
        assertEquals(
            expected = listOf(element = "three"),
            actual = read.getAll(k = "second")
        )
    }

    /** Empty appends neither create nor clear lists. Empty batches also leave the store unchanged. */
    suspend fun ignoresEmptyAppendsAndBatches() {
        val entries = mapOf(pair = "first" to listOf(element = "one"))
        repo.add(toAdd = entries)
        val added = repo.onNewValue.recordDuring {
            repo.add(toAdd = emptyMap())
            repo.set(toSet = emptyMap())
            repo.remove(toRemove = emptyMap())
            repo.add(
                toAdd = mapOf(
                    "first" to emptyList(),
                    "missing" to emptyList()
                )
            )
        }
        assertTrue(actual = added.isEmpty())
        assertFalse(actual = read.contains(k = "missing"))
        assertEquals(
            expected = entries,
            actual = read.getAll()
        )
    }

    /** A mixed removal request only affects actual matches under the specified keys. */
    suspend fun removesSpecificValuesFromKeys() {
        repo.add(
            toAdd = mapOf(
                "first" to listOf(
                    "one",
                    "two"
                ),
                "second" to listOf(element = "one")
            )
        )
        val removed = repo.onValueRemoved.recordDuring {
            repo.remove(
                toRemove = mapOf(
                    "first" to listOf(
                        "one",
                        "missing",
                        "one"
                    ),
                    "missing" to listOf(element = "one")
                )
            )
        }
        assertEquals(
            expected = listOf(element = "first" to "one"),
            actual = removed
        )
        assertEquals(
            expected = mapOf(
                "first" to listOf(element = "two"),
                "second" to listOf(element = "one")
            ),
            actual = read.getAll()
        )
    }

    /** Neither unmatched removals nor unmatched value filters delete entries or report deletions. */
    suspend fun ignoresMissingKeysAndValues() {
        val entries = mapOf(pair = "first" to listOf(element = "one"))
        repo.add(toAdd = entries)
        val cleared = repo.onDataCleared.recordDuring {
            val removed = repo.onValueRemoved.recordDuring {
                repo.remove(
                    toRemove = mapOf(
                        "first" to listOf(element = "missing"),
                        "missing" to listOf(element = "one")
                    )
                )
                repo.remove(
                    k = "first",
                    v = emptyList()
                )
                repo.removeWithValue(v = "missing")
                repo.clearWithValue(v = "missing")
            }
            assertTrue(actual = removed.isEmpty())
        }
        assertTrue(actual = cleared.isEmpty())

        // An explicit clear may report the requested key even when it is absent.
        repo.clear(k = "missing")
        repo.set(
            k = "missing",
            v = emptyList()
        )
        assertEquals(
            expected = entries,
            actual = read.getAll()
        )
    }

    /** Removing a value keeps the other elements of each matching list. */
    suspend fun removesMatchingValueFromAllKeys() {
        repo.add(
            toAdd = mapOf(
                "first" to listOf(
                    "match",
                    "one"
                ),
                "second" to listOf(
                    "two",
                    "match"
                ),
                "third" to listOf(
                    "z",
                    "match",
                    "a",
                    "a"
                )
            )
        )
        repo.removeWithValue(v = "match")
        assertEquals(
            expected = mapOf(
                "first" to listOf(element = "one"),
                "second" to listOf(element = "two"),
                "third" to listOf(
                    "z",
                    "a",
                    "a"
                )
            ),
            actual = read.getAll()
        )
    }

    /** Clearing one list reports its key once and leaves the other list intact. */
    suspend fun clearsValuesForKey() {
        repo.add(
            toAdd = mapOf(
                "first" to listOf(
                    "one",
                    "two"
                ),
                "second" to listOf(element = "three")
            )
        )
        val cleared = repo.onDataCleared.recordDuring {
            repo.clear(k = "first")
        }
        assertEquals(
            expected = listOf(element = "first"),
            actual = cleared
        )
        assertEquals(
            expected = mapOf(pair = "second" to listOf(element = "three")),
            actual = read.getAll()
        )
    }

    /** R01. Clear each matching list once, including all siblings of repeated matches. */
    suspend fun R01ClearsEveryKeyContainingTheValue() {
        repo.add(
            toAdd = mapOf(
                "first" to listOf(
                    "match",
                    "sibling",
                    "match"
                ),
                "second" to listOf(element = "other"),
                "third" to listOf(element = "match")
            )
        )
        val cleared = repo.onDataCleared.recordDuring {
            repo.clearWithValue(v = "match")
        }
        assertEquals(
            expected = listOf(
                "first",
                "third"
            ),
            actual = cleared.sorted()
        )
        assertEquals(
            expected = mapOf(pair = "second" to listOf(element = "other")),
            actual = read.getAll()
        )
    }

    /** Replacing a list publishes its new occurrence and preserves omitted keys. */
    suspend fun replacesValuesForKey() {
        repo.add(
            toAdd = mapOf(
                "first" to listOf(element = "old"),
                "second" to listOf(element = "keep")
            )
        )
        val added = repo.onNewValue.recordDuring {
            repo.set(toSet = mapOf(pair = "first" to listOf(element = "new")))
        }
        assertEquals(
            expected = listOf(element = "first" to "new"),
            actual = added
        )
        assertEquals(
            expected = mapOf(
                "first" to listOf(element = "new"),
                "second" to listOf(element = "keep")
            ),
            actual = read.getAll()
        )
    }
}
