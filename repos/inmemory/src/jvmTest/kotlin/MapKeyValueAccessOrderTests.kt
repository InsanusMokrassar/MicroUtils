package full

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import kotlinx.coroutines.test.runTest
import java.util.LinkedHashMap
import kotlin.test.Test
import kotlin.test.assertEquals

/** Verifies that paging a [MapKeyValueRepo] preserves the backing map's access order. */
class MapKeyValueAccessOrderTests {
    /** Mixed key types use map order, so looking up the first value would shift the next page. */
    @Test
    fun successivePagesKeepKeysAndNullableValuesAligned() = runTest {
        val map = LinkedHashMap<Any, String?>(
            3,
            0.75f,
            true
        )
        map[1] = "A"
        map["two"] = null
        map[3] = "C"
        val repo = MapKeyValueRepo(map = map)
        val keys = map.keys.toList()
        val values = map.values.toList()

        for (index in keys.indices) {
            val page = Pagination(
                page = index,
                size = 1
            )
            assertEquals(
                expected = keys.paginate(with = page),
                actual = repo.keys(pagination = page)
            )
            assertEquals(
                expected = values.paginate(with = page),
                actual = repo.values(pagination = page)
            )
        }

        assertEquals(
            expected = keys,
            actual = map.keys.toList()
        )
    }

    /** Filtering uses natural key order without moving the backing entries into that order. */
    @Test
    fun filteredKeysPreserveAccessOrderAndCountStoredNulls() = runTest {
        val map = LinkedHashMap<Int, String?>(
            3,
            0.75f,
            true
        )
        map[3] = null
        map[1] = null
        map[2] = "B"
        val repo = MapKeyValueRepo(map = map)
        val keys = map.keys.toList()
        val page = FirstPagePagination(size = 1)

        assertEquals(
            expected = listOf(
                3,
                1
            ).paginate(with = page),
            actual = repo.keys(
                v = null,
                pagination = page,
                reversed = true
            )
        )
        assertEquals(
            expected = keys,
            actual = map.keys.toList()
        )
    }
}
