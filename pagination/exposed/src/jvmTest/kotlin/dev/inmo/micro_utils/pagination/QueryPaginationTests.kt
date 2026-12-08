package dev.inmo.micro_utils.pagination

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QueryPaginationTests {
    private object Rows : Table("pagination_rows") {
        val value = integer("sort_value")
    }

    private fun withRows(test: () -> Unit) {
        val database = Database.connect("jdbc:sqlite::memory:", driver = "org.sqlite.JDBC")
        try {
            transaction(database) {
                SchemaUtils.create(Rows)
                Rows.batchInsert(listOf(40, 10, 50, 20, 30)) { value ->
                    this[Rows.value] = value
                }
                test()
            }
        } finally {
            TransactionManager.closeAndUnregister(database)
        }
    }

    @Test
    fun paginatesWithoutAddingOrder() = withRows {
        val page = Rows.selectAll().paginate(Pagination(page = 2, size = 2))

        assertTrue(page.orderByExpressions.isEmpty())
        assertEquals(1, page.toList().size)
    }

    @Test
    fun keepsExistingOrderWithoutOrderByArgument() = withRows {
        val page = Rows.selectAll()
            .orderBy(Rows.value to SortOrder.DESC)
            .paginate(Pagination(page = 1, size = 2))

        assertEquals(listOf(30, 20), page.map { it[Rows.value] })
    }

    @Test
    fun returnsFirstPageInAscendingOrder() = withRows {
        val page = Rows.selectAll().paginate(Pagination(page = 0, size = 2), Rows.value to SortOrder.ASC)

        assertEquals(listOf(10, 20), page.map { it[Rows.value] })
    }

    @Test
    fun returnsDescendingPage() = withRows {
        val page = Rows.selectAll().paginate(Pagination(page = 1, size = 2), Rows.value to SortOrder.DESC)

        assertEquals(listOf(30, 20), page.map { it[Rows.value] })
    }

    @Test
    fun returnsEmptyPagePastTheEnd() = withRows {
        val page = Rows.selectAll().paginate(Pagination(page = 3, size = 2), Rows.value to SortOrder.ASC)

        assertTrue(page.toList().isEmpty())
    }

    @Test
    fun returnsEmptyPageForZeroPageSize() = withRows {
        val page = Rows.selectAll().paginate(Pagination(page = 0, size = 0))

        assertTrue(page.toList().isEmpty())
    }
}
