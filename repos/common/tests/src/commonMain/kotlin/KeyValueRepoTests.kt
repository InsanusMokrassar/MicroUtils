package dev.inmo.micro_utils.repos.common.tests

import com.benasher44.uuid.uuid4
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.set
import dev.inmo.micro_utils.repos.unset
import kotlinx.coroutines.test.TestResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Registers read and write scenarios for a single KV fixture. A fixture can combine a
 * read-only target with a seed writer or a write-only target with a verification reader.
 */
abstract class KeyValueRepoTests<V> : CommonRepoTests<KeyValueRepo<String, V>>() {
    /** Build an assignment input from the example text. */
    protected abstract fun value(text: String): V

    /** Resolve the expected destination when a storage operation converts its input. */
    protected open fun stored(
        key: String,
        input: V
    ): V = input

    /** Supply test data through the writer without exposing it to the read assertions. */
    private fun read(test: suspend ReadKeyValueRepoTests<V>.() -> Unit): TestResult = contract { repo ->
        ReadKeyValueRepoTests(
            repo = repo,
            seed = { inputs ->
                val entries = inputs.mapValues {
                    value(text = it.value)
                }
                repo.set(toSet = entries)
                entries.mapValues { (key, input) ->
                    stored(
                        key = key,
                        input = input
                    )
                }
            },
            absent = stored(
                key = "missing",
                input = value(text = "missing")
            )
        ).test()
    }

    /** Verify a mutation using the corresponding reader and the writer's own events. */
    private fun write(test: suspend WriteKeyValueRepoTests<V>.() -> Unit): TestResult = contract { repo ->
        WriteKeyValueRepoTests(
            repo = repo,
            read = repo,
            value = ::value,
            stored = ::stored
        ).test()
    }

    /** Checks hit and miss results. */
    @Test
    fun getsValueByKey() = read(test = ReadKeyValueRepoTests<V>::getsValueByKey)

    /** Checks ordered values in both directions. */
    @Test
    fun getsValuesByPagination() = read(test = ReadKeyValueRepoTests<V>::getsValuesByPagination)

    /** Checks key pages up to and beyond the last entry. */
    @Test
    fun getsKeysByPagination() = read(test = ReadKeyValueRepoTests<V>::getsKeysByPagination)

    /** Checks matches and non-matches before pagination. */
    @Test
    fun getsKeysMatchingValue() = read(test = ReadKeyValueRepoTests<V>::getsKeysMatchingValue)

    /** Checks membership for stored and missing keys. */
    @Test
    fun checksWhetherKeyExists() = read(test = ReadKeyValueRepoTests<V>::checksWhetherKeyExists)

    /** Checks the empty and populated mapping. */
    @Test
    fun getsAllEntries() = read(test = ReadKeyValueRepoTests<V>::getsAllEntries)

    /** Checks the key count before and after assignment. */
    @Test
    fun countsEntries() = read(test = ReadKeyValueRepoTests<V>::countsEntries)

    /** Checks assignments, replacements and empty writes. */
    @Test
    fun setsEntries() = write(test = WriteKeyValueRepoTests<V>::setsEntries)

    /** Checks deletion and its events for mixed keys. */
    @Test
    fun unsetsEntriesByKeys() = write(test = WriteKeyValueRepoTests<V>::unsetsEntriesByKeys)

    /** Checks deletion of all entries sharing a value. */
    @Test
    fun unsetsEntriesByValues() = write(test = WriteKeyValueRepoTests<V>::unsetsEntriesByValues)

    /** Clear empties the store and repeated clearing adds no removal events. */
    @Test
    fun clearsAllEntries() = contract { repo ->
        repo.set(
            toSet = mapOf(
                "first" to value(text = "one"),
                "second" to value(text = "two")
            )
        )
        val removed = repo.onValueRemoved.recordDuring {
            repo.clear()
            repo.clear()
        }

        assertTrue(actual = repo.getAll().isEmpty())
        assertEquals(
            expected = 0L,
            actual = repo.count()
        )
        assertEquals(
            expected = listOf(
                "first",
                "second"
            ),
            actual = removed.sorted()
        )
    }

    /** Repeat individual writes and replacements across independent keys. */
    @Test
    fun creatingWorksProperly() = contract { repo ->
        val keys = List(size = testSequencesSize) {
            "$it-${uuid4()}"
        }
        repeat(times = 2) {
            for (key in keys) {
                val input = value(text = uuid4().toString())
                repo.set(
                    k = key,
                    v = input
                )
                assertEquals(
                    expected = stored(
                        key = key,
                        input = input
                    ),
                    actual = repo.get(k = key)
                )
            }
        }
    }

    /** Repeated individual deletions remove just the named entry until the store is empty. */
    @Test
    fun unsettingWorksProperly() = contract { repo ->
        val entries = (0 until testSequencesSize).associate {
            "$it-${uuid4()}" to value(text = uuid4().toString())
        }
        repo.set(toSet = entries)
        for ((key, input) in entries) {
            assertEquals(
                expected = stored(
                    key = key,
                    input = input
                ),
                actual = repo.getAll()[key]
            )
            repo.unset(key)
            assertFalse(actual = repo.contains(key = key))
        }

        assertEquals(
            expected = 0L,
            actual = repo.count()
        )
    }
}
