package dev.inmo.micro_utils.repos.common.tests

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.firstIndex
import dev.inmo.micro_utils.pagination.nextPage
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests.New
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests.Registered
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Exercises each read operation against an initially empty store.
 *
 * @param reader Repository whose lookup, pagination and count behavior is under test.
 * @param seed Stores the supplied inputs and returns their registered objects, visible to [reader].
 */
class ReadCRUDRepoTests(
    private val reader: ReadCRUDRepo<Registered, String>,
    private val seed: suspend (List<New>) -> List<Registered>
) {
    /** Populate two distinct records without assuming any particular ID allocation scheme. */
    private suspend fun seedPair() = seed(
        listOf(
            New(data = "first"),
            New(data = "second")
        )
    )

    /** Use the repository's own object order to verify both kinds of page, including empty slices. */
    private suspend fun <T> checkPages(
        load: suspend (Pagination) -> PaginationResult<T>,
        project: (Registered) -> T
    ) {
        val first = FirstPagePagination(size = 1)
        assertPage(
            pagination = first,
            total = 0L,
            expected = emptyList(),
            actual = load(first)
        )

        val created = seedPair()
        assertEquals(
            expected = 2,
            actual = created.size
        )
        val whole = FirstPagePagination(size = 3)
        val ordered = reader.getByPagination(pagination = whole).results
        assertEquals(
            expected = created.sortedBy(selector = Registered::id),
            actual = ordered.sortedBy(selector = Registered::id)
        )

        val expected = ordered.map(transform = project)
        val second = first.nextPage()
        val requests = listOf(
            first,
            second,
            second.nextPage(),
            whole
        )
        for (request in requests) {
            assertPage(
                pagination = request,
                total = 2L,
                expected = expected.drop(n = request.firstIndex).take(n = request.size),
                actual = load(request)
            )
        }
    }

    /** Check that consecutive object pages partition the records and retain the full count. */
    suspend fun getsObjectsByPagination() = checkPages(
        load = reader::getByPagination,
        project = {
            it
        }
    )

    /** Check that ID pages identify the records in the same order as object pages. */
    suspend fun getsIdsByPagination() = checkPages(
        load = reader::getIdsByPagination,
        project = Registered::id
    )

    /** Resolve a stored ID and distinguish a missing ID from any stored object. */
    suspend fun getsObjectById() {
        val created = seed(listOf(element = New(data = "first"))).single()
        assertEquals(
            expected = created,
            actual = reader.getById(id = created.id)
        )
        assertNull(actual = reader.getById(id = "missing"))
    }

    /** Membership must agree with the IDs present in the store. */
    suspend fun checksWhetherIdExists() {
        val created = seed(listOf(element = New(data = "first"))).single()
        assertTrue(actual = reader.contains(id = created.id))
        assertFalse(actual = reader.contains(id = "missing"))
    }

    /** Read the entire ID mapping before and after populating the repository. */
    suspend fun getsAllObjects() {
        assertEquals(
            expected = emptyMap(),
            actual = reader.getAll()
        )
        val created = seedPair()
        assertEquals(
            expected = created.associateBy(keySelector = Registered::id),
            actual = reader.getAll()
        )
    }

    /** Count objects in an empty repository and after two successful creations. */
    suspend fun countsObjects() {
        assertEquals(
            expected = 0L,
            actual = reader.count()
        )
        seedPair()
        assertEquals(
            expected = 2L,
            actual = reader.count()
        )
    }
}
