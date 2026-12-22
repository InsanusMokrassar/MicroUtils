package dev.inmo.micro_utils.repos.exposed.onetomany

import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.optionallyReverse
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import dev.inmo.micro_utils.repos.exposed.*
import dev.inmo.micro_utils.repos.exposed.utils.selectPaginated
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

abstract class AbstractExposedReadKeyValuesRepo<Key, Value>(
    override val database: Database,
    tableName: String? = null
) : ReadKeyValuesRepo<Key, Value>,
    CommonExposedRepo<Key, Value>,
    Table(tableName ?: "") {
    abstract val keyColumn: Column<*>
    abstract val ResultRow.asKey: Key
    override val ResultRow.asId: Key
        get() = asKey
    abstract val selectByValue: (Value) -> Op<Boolean>

    override suspend fun count(k: Key): Long = transaction(database) { selectAll().where { selectById(k) }.count() }

    override suspend fun count(): Long = transaction(database) { selectAll().count() }

    /** Mirror the requested range within a single key before reversing the rows on that page. */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> = transaction(database) {
        val query = selectAll().where {
            selectById(k)
        }
        val count = query.count()
        val first = pagination.firstIndex.toLong()
        val end = (count - first).coerceAtLeast(minimumValue = 0L)
        val limit = end.coerceAtMost(maximumValue = pagination.size.toLong()).toInt()
        val offset = if (reversed) end - limit else first

        query.limit(limit).offset(offset).map {
            it.asObject
        }.optionallyReverse(reverse = reversed).createPaginationResult(
            pagination = pagination,
            commonObjectsNumber = count
        )
    }

    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = transaction(database) {
        select(keyColumn)
            .withDistinct()
            .selectPaginated(pagination, keyColumn, reversed) { it.asKey }
    }

    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = transaction(database) {
        select(keyColumn)
            .where { selectByValue(v) }
            .withDistinct()
            .selectPaginated(pagination, keyColumn, reversed) { it.asKey }
    }

    override suspend fun contains(k: Key): Boolean = transaction(database) {
        selectAll().where { selectById(k) }.limit(1).any()
    }

    override suspend fun contains(k: Key, v: Value): Boolean = transaction(database) {
        selectAll().where { selectById(k).and(selectByValue(v)) }.limit(1).any()
    }

    /** Reverse values inside each group while retaining the keys in their original order. */
    override suspend fun getAll(reverseLists: Boolean): Map<Key, List<Value>> = transaction(database) {
        val query = selectAll()
        query.asSequence().map { it.asKey to it.asObject }.groupBy { it.first }.mapValues {
            it.value.map { it.second }.optionallyReverse(reverse = reverseLists)
        }
    }

    /** Use the same row order for both directions, reversing the resulting values on request. */
    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> = transaction(database) {
        val query = selectAll().where {
            selectById(k)
        }
        query.map {
            it.asObject
        }.optionallyReverse(reverse = reversed)
    }
}
