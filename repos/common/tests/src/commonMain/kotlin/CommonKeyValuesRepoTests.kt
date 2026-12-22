package dev.inmo.micro_utils.repos.common.tests

import com.benasher44.uuid.uuid4
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.repos.*
import korlibs.time.seconds
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.*

abstract class CommonKeyValuesRepoTests : CommonRepoTests<KeyValuesRepo<String, String>>() {
    /** R42. Repeated additions append in order and each occurrence occupies one position in a page. */
    @Test
    fun R42AddPreservesRepeatedValuesAndCounts() = runTest {
        val repo = repoCreator()
        val initial = listOf(
            "x",
            "y",
            "y"
        )
        repo.add(
            k = "key",
            v = initial
        )
        repo.add(
            k = "key",
            v = listOf(element = "y")
        )
        val expected = initial + "y"
        assertEquals(
            expected = expected,
            actual = repo.getAll(k = "key")
        )
        assertEquals(
            expected = 4L,
            actual = repo.count(k = "key")
        )
        assertEquals(
            expected = 4L,
            actual = repo.count()
        )

        val second = Pagination(
            page = 1,
            size = 2
        )
        val values = repo.get(
            k = "key",
            pagination = second,
            reversed = true
        )
        assertEquals(
            expected = expected.reversed().drop(n = 2),
            actual = values.results
        )
        assertEquals(
            expected = 4L,
            actual = values.objectsNumber
        )
        val keys = repo.keys(
            v = "y",
            pagination = second
        )
        assertEquals(
            expected = 1L,
            actual = keys.objectsNumber
        )
        assertTrue(actual = keys.results.isEmpty())
    }

    /** R42. Repeating a key in a batch must not drop earlier additions or removal requests. */
    @Test
    fun R42BatchesKeepEveryListForTheSameKey() = runTest {
        val repo = repoCreator()
        val x = "key" to listOf(element = "x")
        val y = "key" to listOf(element = "y")
        val z = "key" to listOf(element = "z")
        repo.add(
            x,
            y,
            y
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
            actual = repo.getAll(k = "key")
        )

        repo.remove(
            x,
            y
        )
        assertEquals(
            expected = listOf(element = "z"),
            actual = repo.getAll(k = "key")
        )
        repo.remove(
            keysAndValues = listOf(
                z,
                x
            )
        )
        assertFalse(actual = repo.contains(k = "key"))
    }

    /** R42. Replacing a list can change only its multiplicity. An empty replacement deletes the key. */
    @Test
    fun R42SetPreservesRepeatedValuesAndEmptyDeletes() = runTest {
        val repo = repoCreator()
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
            initial
        )) {
            repo.set(
                k = "key",
                v = values
            )
            assertEquals(
                expected = values,
                actual = repo.getAll(k = "key")
            )
        }

        repo.set(
            k = "key",
            v = emptyList()
        )
        assertFalse(actual = repo.contains(k = "key"))
    }

    /** R42. Remove every match, preserve repeated siblings and drop keys without remaining values. */
    @Test
    fun R42RemoveAllOccurrencesAndKeepRepeatedSiblings() = runTest {
        val repo = repoCreator()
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
        repo.remove(
            k = "first",
            v = listOf(element = "x")
        )
        assertEquals(
            expected = siblings,
            actual = repo.getAll(k = "first")
        )
        assertEquals(
            expected = siblings + matches,
            actual = repo.getAll(k = "second")
        )
        repo.removeWithValue(v = "x")
        assertEquals(
            expected = mapOf(
                "first" to siblings,
                "second" to siblings
            ),
            actual = repo.getAll()
        )
        assertFalse(actual = repo.contains(k = "third"))

        repo.remove(
            k = "first",
            v = listOf(element = "y")
        )
        assertFalse(actual = repo.contains(k = "first"))
    }

    @Test
    fun getsValuesForKeyByPagination() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one", "two"), "second" to listOf("three")))

        val firstPage = repo.get("first", Pagination(0, 1))
        val secondPage = repo.get("first", Pagination(1, 1))

        assertEquals(setOf("one", "two"), setOf(firstPage.results.single(), secondPage.results.single()))
        assertEquals(2L, secondPage.objectsNumber)
    }

    @Test
    fun getsKeysByPagination() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one", "two"), "second" to listOf("three")))

        val firstPage = repo.keys(Pagination(0, 1))
        val secondPage = repo.keys(Pagination(1, 1))

        assertEquals(listOf("first", "second"), listOf(firstPage.results.single(), secondPage.results.single()).sorted())
        assertEquals(2L, secondPage.objectsNumber)
    }

    @Test
    fun getsKeysMatchingValue() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("match", "one"), "second" to listOf("other"), "third" to listOf("match")))

        val firstPage = repo.keys("match", Pagination(0, 1))
        val secondPage = repo.keys("match", Pagination(1, 1))

        assertEquals(listOf("first", "third"), listOf(firstPage.results.single(), secondPage.results.single()).sorted())
        assertEquals(2L, secondPage.objectsNumber)
    }

    @Test
    fun checksWhetherKeyExists() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one")))

        assertTrue(repo.contains("first"))
        assertFalse(repo.contains("missing"))
    }

    @Test
    fun checksWhetherKeyContainsValue() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one"), "second" to listOf("two")))

        assertTrue(repo.contains("first", "one"))
        assertFalse(repo.contains("first", "two"))
        assertFalse(repo.contains("missing", "one"))
    }

    @Test
    fun countsValuesByKey() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one", "two", "three"), "second" to listOf("four")))

        assertEquals(3L, repo.count("first"))
        assertEquals(1L, repo.count("second"))
        assertEquals(0L, repo.count("missing"))
    }

    @Test
    fun countsAllKeyValuePairs() = runTest {
        val repo = repoCreator()
        assertEquals(0L, repo.count())

        repo.add(mapOf("first" to listOf("one", "two"), "second" to listOf("three")))

        assertEquals(3L, repo.count())
    }

    @Test
    fun getsAllValuesForKey() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one", "two"), "second" to listOf("three")))

        assertEquals(listOf("one", "two"), repo.getAll("first").sorted())
        assertTrue(repo.getAll("missing").isEmpty())
    }

    @Test
    fun getsAllEntries() = runTest {
        val repo = repoCreator()
        val entries = mapOf("first" to listOf("one", "two"), "second" to listOf("three"))
        repo.add(entries)

        assertEquals(entries, repo.getAll().mapValues { (_, values) -> values.sorted() })
    }

    @Test
    fun addsValuesToKeys() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one")))

        repo.add(mapOf("first" to listOf("two"), "second" to listOf("three")))

        assertEquals(listOf("one", "two"), repo.getAll("first").sorted())
        assertEquals(listOf("three"), repo.getAll("second"))
    }

    @Test
    fun removesSpecificValuesFromKeys() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one", "two"), "second" to listOf("one")))

        repo.remove(mapOf("first" to listOf("one")))

        assertEquals(mapOf("first" to listOf("two"), "second" to listOf("one")), repo.getAll())
    }

    @Test
    fun removesMatchingValueFromAllKeys() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("match", "one"), "second" to listOf("two", "match")))

        repo.removeWithValue("match")

        assertEquals(mapOf("first" to listOf("one"), "second" to listOf("two")), repo.getAll())
    }

    @Test
    fun clearsValuesForKey() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one", "two"), "second" to listOf("three")))

        repo.clear("first")

        assertEquals(mapOf("second" to listOf("three")), repo.getAll())
    }

    /** R01. Clearing a matching key also removes every sibling while preserving unrelated keys. */
    @Test
    fun R01ClearsEveryKeyContainingTheValue() = runTest {
        val repo = repoCreator()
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

        repo.clearWithValue(v = "match")

        assertEquals(
            expected = mapOf(pair = "second" to listOf(element = "other")),
            actual = repo.getAll()
        )
    }

    @Test
    fun replacesValuesForKey() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("old"), "second" to listOf("keep")))

        repo.set(mapOf("first" to listOf("new")))

        assertEquals(mapOf("first" to listOf("new"), "second" to listOf("keep")), repo.getAll())
    }

    @Test
    fun creatingWorksProperly() = runTest(timeout = 240.seconds) {
        val repo = repoCreator()
        val testData = (0 until testSequencesSize).associate {
            ("$it-" + uuid4().toString()) to (0 until 1000).map {
                "$it-" + uuid4().toString()
            }.sorted()
        }
        val updatedTestData = testData.keys.associateWith {
            (0 until 1000).map {
                "$it-" + uuid4().toString()
            }.sorted()
        }
        val addedData = testData.keys.associateWith {
            "$it-" + uuid4().toString()
        }

        updatedTestData.map {
            launch {
                repo.set(it.key, it.value)
                assertContentEquals(it.value.sorted(), repo.getAll(it.key).sorted())
            }
        }.joinAll()

        updatedTestData.map {
            launch {
                repo.set(it.key, it.value)
                val all = repo.getAll(it.key)
                assertContentEquals(it.value.sorted(), all.sorted())
            }
        }.joinAll()

        addedData.forEach {
            repo.add(it.key, it.value)
            assertTrue(repo.contains(it.key, it.value))
        }
    }
}
