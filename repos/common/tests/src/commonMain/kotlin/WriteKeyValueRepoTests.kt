package dev.inmo.micro_utils.repos.common.tests

import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.WriteKeyValueRepo
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tests a writer through a separate view of the same storage.
 *
 * @param repo Writer under test.
 * @param read Independent access to the state after each write.
 * @param value Builds a write input from a test string.
 * @param stored Resolves the expected stored value for an assignment.
 */
class WriteKeyValueRepoTests<V>(
    private val repo: WriteKeyValueRepo<String, V>,
    private val read: ReadKeyValueRepo<String, V>,
    private val value: (String) -> V,
    private val stored: (String, V) -> V
) {
    /** Empty batches leave the old value intact. A replacement publishes its final value once. */
    suspend fun setsEntries() {
        val old = value("old")
        val updated = value("updated")
        val new = value("new")
        repo.set(toSet = mapOf(pair = "first" to old))

        val removed = repo.onValueRemoved.recordDuring {
            val assignments = repo.onNewValue.recordDuring {
                repo.set(toSet = emptyMap())
                assertEquals(
                    expected = stored(
                        "first",
                        old
                    ),
                    actual = read.get(k = "first")
                )
                repo.set(
                    toSet = mapOf(
                        "first" to updated,
                        "second" to new
                    )
                )
            }
            val expected = mapOf(
                "first" to stored(
                    "first",
                    updated
                ),
                "second" to stored(
                    "second",
                    new
                )
            )
            assertEquals(
                expected = expected.toList(),
                actual = assignments.sortedBy {
                    it.first
                }
            )
            assertEquals(
                expected = expected,
                actual = read.getAll()
            )
        }
        assertTrue(actual = removed.isEmpty())
    }

    /** A repeated or absent key cannot produce another deletion. */
    suspend fun unsetsEntriesByKeys() {
        val retained = value("three")
        repo.set(
            toSet = mapOf(
                "first" to value("one"),
                "second" to value("two"),
                "third" to retained
            )
        )
        val removed = repo.onValueRemoved.recordDuring {
            repo.unset(toUnset = emptyList())
            repo.unset(
                toUnset = listOf(
                    "first",
                    "missing",
                    "second",
                    "first"
                )
            )
            repo.unset(toUnset = listOf(element = "second"))
        }
        assertEquals(
            expected = listOf(
                "first",
                "second"
            ),
            actual = removed.sorted()
        )
        assertEquals(
            expected = mapOf(
                pair = "third" to stored(
                    "third",
                    retained
                )
            ),
            actual = read.getAll()
        )
    }

    /** A matching value removes every matching entry, leaving unrelated entries and events intact. */
    suspend fun unsetsEntriesByValues() {
        val match = value("match")
        val entries = mapOf(
            "first" to match,
            "second" to value("other"),
            "third" to match
        )
        repo.set(toSet = entries)
        val expected = entries.mapValues { (key, input) ->
            stored(
                key,
                input
            )
        }
        val target = expected.getValue(key = "first")
        val removed = repo.onValueRemoved.recordDuring {
            repo.unsetWithValues(toUnset = emptyList())
            repo.unsetWithValues(
                toUnset = listOf(
                    stored(
                        "missing",
                        value("missing")
                    ),
                    target,
                    target
                )
            )
            repo.unsetWithValues(toUnset = listOf(element = target))
        }
        assertEquals(
            expected = expected.filterValues {
                it == target
            }.keys.sorted(),
            actual = removed.sorted()
        )
        assertEquals(
            expected = expected.filterValues {
                it != target
            },
            actual = read.getAll()
        )
    }
}
