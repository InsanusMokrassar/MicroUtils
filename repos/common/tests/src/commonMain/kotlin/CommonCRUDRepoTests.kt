package dev.inmo.micro_utils.repos.common.tests

import com.benasher44.uuid.uuid4
import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.create
import dev.inmo.micro_utils.repos.deleteById
import kotlinx.coroutines.test.TestResult
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Registers CRUD scenarios for implementations that create records with distinct string IDs.
 * A fixture may pair a reader and a writer over the same storage.
 */
abstract class CommonCRUDRepoTests : CommonRepoTests<CRUDRepo<CommonCRUDRepoTests.Registered, String, CommonCRUDRepoTests.New>>() {
    /**
     * Creation or replacement input.
     *
     * @property data Payload to store without modification.
     */
    @Serializable
    data class New(
        val data: String
    )

    /**
     * Stored object returned by queries and change events.
     *
     * @property id Repository-assigned identifier, retained across updates.
     * @property data Most recently written payload.
     */
    @Serializable
    data class Registered(
        val id: String,
        val data: String
    )

    /** Seed the reader through the creation operation of the same fixture. */
    private fun read(test: suspend ReadCRUDRepoTests.() -> Unit): TestResult = contract { repo ->
        ReadCRUDRepoTests(
            reader = repo,
            seed = repo::create
        ).test()
    }

    /** Verify writes through the fixture's read interface and event streams. */
    private fun write(test: suspend WriteCRUDRepoTests.() -> Unit): TestResult = contract { repo ->
        WriteCRUDRepoTests(
            writer = repo,
            reader = repo
        ).test()
    }

    /** Checks object pages in repository order. */
    @Test
    fun getsObjectsByPagination() = read(test = ReadCRUDRepoTests::getsObjectsByPagination)

    /** Checks ID pages against the corresponding objects. */
    @Test
    fun getsIdsByPagination() = read(test = ReadCRUDRepoTests::getsIdsByPagination)

    /** Checks lookup by present and absent ID. */
    @Test
    fun getsObjectById() = read(test = ReadCRUDRepoTests::getsObjectById)

    /** Checks membership by present and absent ID. */
    @Test
    fun checksWhetherIdExists() = read(test = ReadCRUDRepoTests::checksWhetherIdExists)

    /** Checks empty and populated ID mappings. */
    @Test
    fun getsAllObjects() = read(test = ReadCRUDRepoTests::getsAllObjects)

    /** Checks counts before and after creation. */
    @Test
    fun countsObjects() = read(test = ReadCRUDRepoTests::countsObjects)

    /** Checks creations and empty input. */
    @Test
    fun createsObjects() = write(test = WriteCRUDRepoTests::createsObjects)

    /** Checks single updates with present and missing IDs. */
    @Test
    fun updatesObjectById() = write(test = WriteCRUDRepoTests::updatesObjectById)

    /** Checks batch updates with missing IDs and empty input. */
    @Test
    fun updatesObjectsInBatch() = write(test = WriteCRUDRepoTests::updatesObjectsInBatch)

    /** R43. A batch returns just the stored final object for a repeated ID. */
    @Test
    fun R43RepeatedIdReturnsFinalObject() = write(test = WriteCRUDRepoTests::R43RepeatedIdReturnsFinalObject)

    /** Checks deletion of existing, missing and repeated IDs. */
    @Test
    fun deletesObjectsByIds() = write(test = WriteCRUDRepoTests::deletesObjectsByIds)

    /** Repeatedly create and replace individual objects, checking every lookup and both complete mappings. */
    @Test
    fun creatingWorksProperly() = contract { repo ->
        val created = List(size = testSequencesSize) { index ->
            val input = New(data = "$index-${uuid4()}")
            val item = repo.create(input).single()
            assertEquals(
                expected = input.data,
                actual = item.data
            )
            assertEquals(
                expected = item,
                actual = repo.getById(id = item.id)
            )
            item
        }
        assertEquals(
            expected = created.associateBy(keySelector = Registered::id),
            actual = repo.getAll()
        )

        val updated = created.mapIndexed { index, item ->
            val input = New(data = "$index-${uuid4()}")
            val replacement = repo.update(
                id = item.id,
                value = input
            ) ?: error(message = "Unable to update $item")
            assertEquals(
                expected = item.copy(data = input.data),
                actual = replacement
            )
            assertEquals(
                expected = replacement,
                actual = repo.getById(id = replacement.id)
            )
            replacement
        }
        assertEquals(
            expected = updated.associateBy(keySelector = Registered::id),
            actual = repo.getAll()
        )
    }

    /** Delete a batch one object at a time until no ID remains. */
    @Test
    fun removingWorksProperly() = contract { repo ->
        val inputs = List(size = testSequencesSize) {
            New(data = "$it-${uuid4()}")
        }
        val created = repo.create(values = inputs)
        assertEquals(
            expected = testSequencesSize,
            actual = created.size
        )
        for (item in created) {
            assertEquals(
                expected = item,
                actual = repo.getAll()[item.id]
            )
            repo.deleteById(item.id)
            assertFalse(actual = repo.contains(id = item.id))
        }
        assertEquals(
            expected = 0L,
            actual = repo.count()
        )
    }
}
