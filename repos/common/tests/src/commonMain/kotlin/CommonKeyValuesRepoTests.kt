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

    @Test
    fun clearsMatchingValueAndDropsEmptyKeys() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("match", "keep"), "second" to listOf("other"), "third" to listOf("match")))

        repo.clearWithValue("match")

        assertEquals(mapOf("first" to listOf("keep"), "second" to listOf("other")), repo.getAll())
    }

    @Test
    fun replacesValuesForKey() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("old"), "second" to listOf("keep")))

        repo.set(mapOf("first" to listOf("new")))

        assertEquals(mapOf("first" to listOf("new"), "second" to listOf("keep")), repo.getAll())
    }

    @Test
    fun creatingWorksProperly() = runTest(timeout = 120.seconds) {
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
