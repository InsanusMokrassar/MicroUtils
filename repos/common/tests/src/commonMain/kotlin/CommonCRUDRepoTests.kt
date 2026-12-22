package dev.inmo.micro_utils.repos.common.tests

import com.benasher44.uuid.uuid4
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.create
import dev.inmo.micro_utils.repos.deleteById
import korlibs.time.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.*

abstract class CommonCRUDRepoTests : CommonRepoTests<CRUDRepo<CommonCRUDRepoTests.Registered, String, CommonCRUDRepoTests.New>>() {
    @Serializable
    data class New(
        val data: String
    )
    @Serializable
    data class Registered(
        val id: String,
        val data: String
    )

    @Test
    fun getsObjectsByPagination() = runTest {
        val repo = repoCreator()
        val created = repo.create(listOf(New("first"), New("second")))

        val firstPage = repo.getByPagination(Pagination(0, 1))
        val secondPage = repo.getByPagination(Pagination(1, 1))

        assertEquals(created.toSet(), setOf(firstPage.results.single(), secondPage.results.single()))
        assertEquals(2L, secondPage.objectsNumber)
    }

    @Test
    fun getsIdsByPagination() = runTest {
        val repo = repoCreator()
        val created = repo.create(listOf(New("first"), New("second")))

        val firstPage = repo.getIdsByPagination(Pagination(0, 1))
        val secondPage = repo.getIdsByPagination(Pagination(1, 1))

        assertEquals(created.map { it.id }.toSet(), setOf(firstPage.results.single(), secondPage.results.single()))
        assertEquals(2L, secondPage.objectsNumber)
    }

    @Test
    fun getsObjectById() = runTest {
        val repo = repoCreator()
        val created = repo.create(listOf(New("first"))).single()

        assertEquals(created, repo.getById(created.id))
        assertNull(repo.getById("missing"))
    }

    @Test
    fun checksWhetherIdExists() = runTest {
        val repo = repoCreator()
        val created = repo.create(listOf(New("first"))).single()

        assertTrue(repo.contains(created.id))
        assertFalse(repo.contains("missing"))
    }

    @Test
    fun getsAllObjects() = runTest {
        val repo = repoCreator()
        val created = repo.create(listOf(New("first"), New("second")))

        assertEquals(created.associateBy { it.id }, repo.getAll())
    }

    @Test
    fun countsObjects() = runTest {
        val repo = repoCreator()
        assertEquals(0L, repo.count())

        repo.create(listOf(New("first"), New("second")))

        assertEquals(2L, repo.count())
    }

    @Test
    fun createsObjects() = runTest {
        val repo = repoCreator()

        val created = repo.create(listOf(New("first"), New("second")))

        assertEquals(listOf("first", "second"), created.map { it.data }.sorted())
        created.forEach { assertEquals(it, repo.getById(it.id)) }
    }

    @Test
    fun updatesObjectById() = runTest {
        val repo = repoCreator()
        val created = repo.create(listOf(New("first"))).single()
        val expected = created.copy(data = "updated")

        assertEquals(expected, repo.update(created.id, New("updated")))
        assertEquals(expected, repo.getById(created.id))
        assertNull(repo.update("missing", New("updated")))
    }

    @Test
    fun updatesObjectsInBatch() = runTest {
        val repo = repoCreator()
        val (first, second) = repo.create(listOf(New("first"), New("second")))
        val expected = listOf(first.copy(data = "updated first"), second.copy(data = "updated second"))

        val updated = repo.update(listOf(first.id to New("updated first"), second.id to New("updated second")))

        assertEquals(expected.sortedBy { it.id }, updated.sortedBy { it.id })
        assertEquals(expected.associateBy { it.id }, repo.getAll())
    }

    /** R43. A batch returns just the stored final object for a repeated ID. */
    @Test
    fun R43RepeatedIdReturnsFinalObject() = runTest {
        val repo = repoCreator()
        val created = repo.create(values = listOf(element = New(data = "old"))).single()
        val expected = created.copy(data = "two")
        val updated = repo.update(
            values = listOf(
                created.id to New(data = "one"),
                created.id to New(data = "two")
            )
        )

        assertEquals(
            expected = listOf(element = expected),
            actual = updated
        )
        assertEquals(
            expected = expected,
            actual = repo.getById(id = created.id)
        )
    }

    @Test
    fun deletesObjectsByIds() = runTest {
        val repo = repoCreator()
        val (first, second, third) = repo.create(listOf(New("first"), New("second"), New("third")))

        repo.deleteById(listOf(first.id, second.id))

        assertEquals(mapOf(third.id to third), repo.getAll())
    }

    @Test
    fun creatingWorksProperly() = runTest(timeout = 240.seconds) {
        val crudRepo = repoCreator()
        val testData = (0 until testSequencesSize).map {
            ("$it-" + uuid4().toString())
        }
        val updatedTestData = (0 until 1000).map {
            ("$it-" + uuid4().toString())
        }

        val registereds = testData.map {
            val created = crudRepo.create(New(it)).first()
            assertEquals(it, created.data)
            assertEquals(crudRepo.getById(created.id), created)
            created
        }

        crudRepo.getAll().forEach { (id, value) ->
            assertTrue {
                registereds.first {
                    it.id == id
                } == value
            }
        }
        val updatedRegistereds = registereds.mapIndexed { i, it ->
            val updated = crudRepo.update(it.id, New(updatedTestData[i])) ?: error("Unable to update data for $it")
            assertEquals(updatedTestData[i], updated.data)
            assertEquals(crudRepo.getById(updated.id), updated)
            updated
        }
        crudRepo.getAll().forEach { (id, value) ->
            assertTrue {
                updatedRegistereds.first {
                    it.id == id
                } == value
            }
        }
    }
    @Test
    fun removingWorksProperly() = runTest {
        val crudRepo = repoCreator()
        val testData = (0 until testSequencesSize).map {
            (it.toString() + uuid4().toString())
        }
        val registereds = crudRepo.create(testData.map { New(it) })

        registereds.forEach {
            val id = it.id
            assertTrue {
                crudRepo.getAll()[id] == it
            }

            crudRepo.deleteById(id)
            assertFalse {
                crudRepo.contains(id)
            }
        }
        assertEquals(0, crudRepo.count())
    }
}
