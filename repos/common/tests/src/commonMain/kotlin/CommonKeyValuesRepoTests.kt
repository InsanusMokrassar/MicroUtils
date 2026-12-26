package dev.inmo.micro_utils.repos.common.tests

import com.benasher44.uuid.uuid4
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.add
import dev.inmo.micro_utils.repos.set
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * Registers the ordered-list scenarios on every platform. The fixture can provide separate
 * read and write implementations over shared storage or a single combined repository.
 */
abstract class CommonKeyValuesRepoTests : CommonRepoTests<KeyValuesRepo<String, String>>() {
    /** Number of values per key in the concurrent replacement test. */
    protected open val testValuesPerKey = 1000

    /** Supply the examples through a writer while testing only the reader. */
    private fun read(test: suspend ReadKeyValuesRepoTests.() -> Unit): TestResult = contract { repo ->
        ReadKeyValuesRepoTests(
            repo = repo,
            seed = repo::add
        ).test()
    }

    /** Verify the writer's changes through the corresponding reader. */
    private fun write(test: suspend WriteKeyValuesRepoTests.() -> Unit): TestResult = contract { repo ->
        WriteKeyValuesRepoTests(
            repo = repo,
            read = repo
        ).test()
    }

    /** Checks list pages in both directions. */
    @Test
    fun getsValuesForKeyByPagination() = read(test = ReadKeyValuesRepoTests::getsValuesForKeyByPagination)

    /** Checks distinct key pages in repository order. */
    @Test
    fun getsKeysByPagination() = read(test = ReadKeyValuesRepoTests::getsKeysByPagination)

    /** Checks that repeated matches contribute one key. */
    @Test
    fun getsKeysMatchingValue() = read(test = ReadKeyValuesRepoTests::getsKeysMatchingValue)

    /** Checks missing lists and unmatched filters. */
    @Test
    fun emptyPagesPreserveRequestedWindow() = read(test = ReadKeyValuesRepoTests::emptyPagesPreserveRequestedWindow)

    /** Checks key pages and whole-map reads in an empty repository. */
    @Test
    fun readsEmptyRepository() = read(test = ReadKeyValuesRepoTests::readsEmptyRepository)

    /** Checks present and missing lists. */
    @Test
    fun checksWhetherKeyExists() = read(test = ReadKeyValuesRepoTests::checksWhetherKeyExists)

    /** Checks membership under the requested key. */
    @Test
    fun checksWhetherKeyContainsValue() = read(test = ReadKeyValuesRepoTests::checksWhetherKeyContainsValue)

    /** Checks lengths of present and missing lists. */
    @Test
    fun countsValuesByKey() = read(test = ReadKeyValuesRepoTests::countsValuesByKey)

    /** Checks distinct key-value pairs in empty and populated storage. */
    @Test
    fun countsAllKeyValuePairs() = read(test = ReadKeyValuesRepoTests::countsAllKeyValuePairs)

    /** Checks full lists and reverse reads. */
    @Test
    fun getsAllValuesForKey() = read(test = ReadKeyValuesRepoTests::getsAllValuesForKey)

    /** Checks full maps and reversal of each list. */
    @Test
    fun getsAllEntries() = read(test = ReadKeyValuesRepoTests::getsAllEntries)

    /** R42. Checks addition events, counts and pages after repeated inputs. */
    @Test
    fun R42AddIgnoresRepeatedValues() = write(
        test = WriteKeyValuesRepoTests::R42AddIgnoresRepeatedValues
    )

    /** R42. Checks batches containing the same key more than once. */
    @Test
    fun R42BatchesKeepEveryListForTheSameKey() = write(
        test = WriteKeyValuesRepoTests::R42BatchesKeepEveryListForTheSameKey
    )

    /** R42. Checks replacement order, uniqueness and deletion. */
    @Test
    fun R42SetKeepsFirstOccurrencesAndEmptyDeletes() = write(
        test = WriteKeyValuesRepoTests::R42SetKeepsFirstOccurrencesAndEmptyDeletes
    )

    /** R42. Checks removal events and surviving values across matching keys. */
    @Test
    fun R42RemoveReportsEachPairOnce() = write(
        test = WriteKeyValuesRepoTests::R42RemoveReportsEachPairOnce
    )

    /** Checks appending to existing and missing lists. */
    @Test
    fun addsValuesToKeys() = write(test = WriteKeyValuesRepoTests::addsValuesToKeys)

    /** Checks that empty inputs leave storage and addition events untouched. */
    @Test
    fun ignoresEmptyAppendsAndBatches() = write(test = WriteKeyValuesRepoTests::ignoresEmptyAppendsAndBatches)

    /** Checks a removal batch with both matches and misses. */
    @Test
    fun removesSpecificValuesFromKeys() = write(test = WriteKeyValuesRepoTests::removesSpecificValuesFromKeys)

    /** Checks deletion requests without matches. */
    @Test
    fun ignoresMissingKeysAndValues() = write(test = WriteKeyValuesRepoTests::ignoresMissingKeysAndValues)

    /** Checks removal by value with surviving siblings. */
    @Test
    fun removesMatchingValueFromAllKeys() = write(test = WriteKeyValuesRepoTests::removesMatchingValueFromAllKeys)

    /** Checks explicit list deletion and its event. */
    @Test
    fun clearsValuesForKey() = write(test = WriteKeyValuesRepoTests::clearsValuesForKey)

    /** R01. Checks whole-list deletion by value. */
    @Test
    fun R01ClearsEveryKeyContainingTheValue() = write(
        test = WriteKeyValuesRepoTests::R01ClearsEveryKeyContainingTheValue
    )

    /** Checks that a replacement leaves unmentioned keys intact. */
    @Test
    fun replacesValuesForKey() = write(test = WriteKeyValuesRepoTests::replacesValuesForKey)

    /** Checks required clear events and any supported whole-list notifications. */
    @Test
    fun reportsWholeListChangesWhenAvailable() = contract { repo ->
        KeyValuesChangesTests(
            changes = repo,
            writer = repo
        ).reportsWholeListChangesWhenAvailable()
    }

    /** Concurrent appends to the same key must create just one copy of the value. */
    @Test
    fun concurrentAppendsKeepOnePair() = contract { repo ->
        List(size = 4) {
            launch {
                repo.add(
                    k = "key",
                    v = listOf(element = "value")
                )
            }
        }.joinAll()
        assertContentEquals(
            expected = listOf(element = "value"),
            actual = repo.getAll(k = "key")
        )
    }

    /** Repeat concurrent assignments across independent keys and append one more value per key. */
    @Test
    fun creatingWorksProperly() = contract { repo ->
        val entries = (0 until testSequencesSize).associate { index ->
            "$index-${uuid4()}" to List(size = testValuesPerKey) {
                "$it-${uuid4()}"
            }.sorted()
        }

        repeat(times = 2) {
            entries.map { (key, values) ->
                launch {
                    repo.set(
                        k = key,
                        v = values
                    )
                    assertContentEquals(
                        expected = values,
                        actual = repo.getAll(k = key)
                    )
                }
            }.joinAll()
        }

        for (key in entries.keys) {
            val value = "$key-${uuid4()}"
            repo.add(
                k = key,
                v = arrayOf(value)
            )
            assertTrue(
                actual = repo.contains(
                    k = key,
                    v = value
                )
            )
        }
    }
}
