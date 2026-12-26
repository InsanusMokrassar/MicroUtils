package dev.inmo.micro_utils.repos.common.tests

import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import kotlin.test.assertEquals

/** Checks the requested window and the total before slicing, including empty pages. */
fun <T> assertPage(
    pagination: Pagination,
    total: Long,
    expected: List<T>,
    actual: PaginationResult<T>
) {
    assertEquals(
        expected = pagination.page,
        actual = actual.page,
        message = "Page number"
    )
    assertEquals(
        expected = pagination.size,
        actual = actual.size,
        message = "Page size"
    )
    assertEquals(
        expected = total,
        actual = actual.objectsNumber,
        message = "Total before paging"
    )
    assertEquals(
        expected = expected,
        actual = actual.results,
        message = "Page contents"
    )
}

/** Verify both directions and a request beyond the end without using the repository's paginator. */
internal suspend fun <T> assertPages(
    expected: List<T>,
    request: suspend (Pagination, Boolean) -> PaginationResult<T>
) {
    for (reversed in listOf(
        false,
        true
    )) {
        val ordered = if (reversed) expected.reversed() else expected
        for (size in 1..2) {
            val pastEnd = (expected.size + size - 1) / size
            for (page in 0..pastEnd) {
                val pagination = Pagination(
                    page = page,
                    size = size
                )
                assertPage(
                    pagination = pagination,
                    total = expected.size.toLong(),
                    expected = ordered.drop(n = page * size).take(n = size),
                    actual = request(
                        pagination,
                        reversed
                    )
                )
            }
        }
    }
}
