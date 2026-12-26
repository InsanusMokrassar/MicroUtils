package dev.inmo.micro_utils.repos.common.tests

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import dev.inmo.micro_utils.repos.WriteCRUDRepo
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests.New
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests.Registered
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Exercises mutations and change notifications against an initially empty store.
 *
 * @param writer Repository under test, with all three event streams ready for collection.
 * @param reader View of the same storage for verifying the effects of each write.
 */
class WriteCRUDRepoTests(
    private val writer: WriteCRUDRepo<Registered, String, New>,
    private val reader: ReadCRUDRepo<Registered, String>
) {
    /**
     * Check all three streams for the same calls, including the streams expected to stay silent.
     * Compare lists by ID to preserve duplicate events without prescribing a delivery order.
     * The action may fill [created] with objects whose IDs are assigned during creation.
     */
    private suspend fun assertEvents(
        created: List<Registered> = emptyList(),
        updated: List<Registered> = emptyList(),
        deleted: List<String> = emptyList(),
        action: suspend () -> Unit
    ) {
        val creations = writer.newObjectsFlow.recordDuring {
            val updates = writer.updatedObjectsFlow.recordDuring {
                val deletions = writer.deletedObjectsIdsFlow.recordDuring(action = action)
                assertEquals(
                    expected = deleted.sorted(),
                    actual = deletions.sorted(),
                    message = "Deleted IDs"
                )
            }
            assertEquals(
                expected = updated.sortedBy(selector = Registered::id),
                actual = updates.sortedBy(selector = Registered::id),
                message = "Updated objects"
            )
        }
        assertEquals(
            expected = created.sortedBy(selector = Registered::id),
            actual = creations.sortedBy(selector = Registered::id),
            message = "Created objects"
        )
    }

    /** Each returned object is stored and announced once. An empty creation changes nothing. */
    suspend fun createsObjects() {
        val created = mutableListOf<Registered>()
        assertEvents(created = created) {
            created += writer.create(
                values = listOf(
                    New(data = "first"),
                    New(data = "second")
                )
            )
            assertEquals(
                expected = emptyList(),
                actual = writer.create(values = emptyList())
            )
        }

        assertEquals(
            expected = listOf(
                "first",
                "second"
            ),
            actual = created.map(transform = Registered::data).sorted()
        )
        for (item in created) {
            assertEquals(
                expected = item,
                actual = reader.getById(id = item.id)
            )
        }
        assertEquals(
            expected = created.associateBy(keySelector = Registered::id),
            actual = reader.getAll()
        )
    }

    /** A single update keeps its ID. A missing ID neither creates a record nor triggers an event. */
    suspend fun updatesObjectById() {
        val created = writer.create(values = listOf(element = New(data = "first"))).single()
        val expected = created.copy(data = "updated")
        assertEvents(updated = listOf(element = expected)) {
            assertEquals(
                expected = expected,
                actual = writer.update(
                    id = created.id,
                    value = New(data = expected.data)
                )
            )
            assertNull(
                actual = writer.update(
                    id = "missing",
                    value = New(data = "ignored")
                )
            )
        }

        assertEquals(
            expected = expected,
            actual = reader.getById(id = created.id)
        )
        assertNull(actual = reader.getById(id = "missing"))
    }

    /** A mixed batch skips missing IDs and an empty batch leaves every stored object unchanged. */
    suspend fun updatesObjectsInBatch() {
        val (first, second) = writer.create(
            values = listOf(
                New(data = "first"),
                New(data = "second")
            )
        )
        val expected = listOf(
            first.copy(data = "updated first"),
            second.copy(data = "updated second")
        )
        assertEvents(updated = expected) {
            val updated = writer.update(
                values = listOf(
                    first.id to New(data = "updated first"),
                    "missing" to New(data = "ignored"),
                    second.id to New(data = "updated second")
                )
            )
            assertEquals(
                expected = expected.sortedBy(selector = Registered::id),
                actual = updated.sortedBy(selector = Registered::id)
            )
            assertEquals(
                expected = emptyList(),
                actual = writer.update(values = emptyList())
            )
        }

        assertEquals(
            expected = expected.associateBy(keySelector = Registered::id),
            actual = reader.getAll()
        )
    }

    /** R43. Apply repeated inputs in order, returning and emitting only the final stored object. */
    suspend fun R43RepeatedIdReturnsFinalObject() {
        val created = writer.create(values = listOf(element = New(data = "old"))).single()
        val expected = created.copy(data = "two")
        assertEvents(updated = listOf(element = expected)) {
            val updated = writer.update(
                values = listOf(
                    created.id to New(data = "one"),
                    created.id to New(data = "two")
                )
            )
            assertEquals(
                expected = listOf(element = expected),
                actual = updated
            )
        }

        assertEquals(
            expected = expected,
            actual = reader.getById(id = created.id)
        )
    }

    /** Delete only existing IDs once each and leave unrelated objects visible through all queries. */
    suspend fun deletesObjectsByIds() {
        val (first, second, third) = writer.create(
            values = listOf(
                New(data = "first"),
                New(data = "second"),
                New(data = "third")
            )
        )
        val deleted = listOf(
            first.id,
            second.id
        )
        assertEvents(deleted = deleted) {
            writer.deleteById(
                ids = listOf(
                    first.id,
                    "missing",
                    second.id,
                    first.id
                )
            )
        }
        assertEvents {
            writer.deleteById(ids = emptyList())
            writer.deleteById(ids = deleted)
        }

        for (id in deleted) {
            assertNull(actual = reader.getById(id = id))
            assertFalse(actual = reader.contains(id = id))
        }
        assertEquals(
            expected = mapOf(pair = third.id to third),
            actual = reader.getAll()
        )
        assertEquals(
            expected = 1L,
            actual = reader.count()
        )
        val page = FirstPagePagination(size = 3)
        assertPage(
            pagination = page,
            total = 1L,
            expected = listOf(element = third),
            actual = reader.getByPagination(pagination = page)
        )
        assertPage(
            pagination = page,
            total = 1L,
            expected = listOf(element = third.id),
            actual = reader.getIdsByPagination(pagination = page)
        )
    }
}
