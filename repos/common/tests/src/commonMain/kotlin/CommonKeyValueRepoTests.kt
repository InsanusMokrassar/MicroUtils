package dev.inmo.micro_utils.repos.common.tests

import com.benasher44.uuid.uuid4
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.repos.*
import korlibs.time.seconds
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

abstract class CommonKeyValueRepoTests : CommonRepoTests<KeyValueRepo<String, String>>() {
    @Test
    fun getsValueByKey() = runTest {
        val repo = repoCreator()
        repo.set(mapOf("first" to "one"))

        assertEquals("one", repo.get("first"))
        assertNull(repo.get("missing"))
    }

    @Test
    fun getsValuesByPagination() = runTest {
        val repo = repoCreator()
        repo.set(mapOf("first" to "one", "second" to "two"))

        val page = repo.values(Pagination(1, 1))

        assertEquals(listOf("two"), page.results)
        assertEquals(2L, page.objectsNumber)
    }

    @Test
    fun getsKeysByPagination() = runTest {
        val repo = repoCreator()
        repo.set(mapOf("first" to "one", "second" to "two"))

        val page = repo.keys(Pagination(1, 1))

        assertEquals(listOf("second"), page.results)
        assertEquals(2L, page.objectsNumber)
    }

    @Test
    fun getsKeysMatchingValue() = runTest {
        val repo = repoCreator()
        repo.set(mapOf("first" to "match", "second" to "other", "third" to "match"))

        val page = repo.keys("match", Pagination(1, 1))

        assertEquals(listOf("third"), page.results)
        assertEquals(2L, page.objectsNumber)
    }

    @Test
    fun checksWhetherKeyExists() = runTest {
        val repo = repoCreator()
        repo.set(mapOf("first" to "one"))

        assertTrue(repo.contains("first"))
        assertFalse(repo.contains("missing"))
    }

    @Test
    fun getsAllEntries() = runTest {
        val repo = repoCreator()
        val entries = mapOf("first" to "one", "second" to "two")
        repo.set(entries)

        assertEquals(entries, repo.getAll())
    }

    @Test
    fun countsEntries() = runTest {
        val repo = repoCreator()
        assertEquals(0L, repo.count())

        repo.set(mapOf("first" to "one", "second" to "two"))

        assertEquals(2L, repo.count())
    }

    @Test
    fun setsEntries() = runTest {
        val repo = repoCreator()
        repo.set(mapOf("first" to "old"))

        repo.set(mapOf("first" to "updated", "second" to "new"))

        assertEquals("updated", repo.get("first"))
        assertEquals("new", repo.get("second"))
    }

    @Test
    fun unsetsEntriesByKeys() = runTest {
        val repo = repoCreator()
        repo.set(mapOf("first" to "one", "second" to "two", "third" to "three"))

        repo.unset(listOf("first", "second"))

        assertEquals(mapOf("third" to "three"), repo.getAll())
    }

    @Test
    fun unsetsEntriesByValues() = runTest {
        val repo = repoCreator()
        repo.set(mapOf("first" to "match", "second" to "other", "third" to "match"))

        repo.unsetWithValues(listOf("match"))

        assertEquals(mapOf("second" to "other"), repo.getAll())
    }

    @Test
    fun clearsAllEntries() = runTest {
        val repo = repoCreator()
        repo.set(mapOf("first" to "one", "second" to "two"))

        repo.clear()

        assertTrue(repo.getAll().isEmpty())
    }

    @Test
    fun creatingWorksProperly() = runTest(timeout = 120.seconds) {
        val repo = repoCreator()
        val testData = (0 until testSequencesSize).associate {
            ("$it-" + uuid4().toString()) to "$it-" + uuid4().toString()
        }
        val updatedTestData = testData.keys.associateWith {
            "$it-" + uuid4().toString()
        }

        testData.forEach {
            repo.set(it.key, it.value)
            assertEquals(it.value, repo.get(it.key))
        }

        updatedTestData.forEach {
            repo.set(it.key, it.value)
            assertEquals(repo.get(it.key), it.value)
        }
    }
    @Test
    fun unsettingWorksProperly() = runTest {
        val repo = repoCreator()
        val testData = (0 until testSequencesSize).associate {
            (it.toString() + uuid4().toString()) to uuid4().toString()
        }

        repo.set(testData)

        testData.forEach {
            val id = it.key
            assertTrue {
                repo.getAll()[id] == it.value
            }

            repo.unset(id)
            assertFalse {
                repo.contains(id)
            }
        }
        assertEquals(0, repo.count())
    }
}
