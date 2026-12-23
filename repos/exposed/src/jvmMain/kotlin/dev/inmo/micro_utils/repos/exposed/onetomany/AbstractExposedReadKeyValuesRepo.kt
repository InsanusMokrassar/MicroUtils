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

/**
 * Reads lists from an Exposed table with one row per value occurrence. Key pages select distinct keys
 * in [keyColumn] order. Value lists follow [selectAll] row order. Its default query has no explicit
 * ordering, so a stable list order across queries requires an ordered query from the subclass.
 *
 * @param database Database used for read transactions.
 * @param tableName SQL table name, derived by Exposed when omitted.
 */
abstract class AbstractExposedReadKeyValuesRepo<Key, Value>(
    /** Runs both the list queries and the distinct-key queries against this database. */
    override val database: Database,
    tableName: String? = null
) : ReadKeyValuesRepo<Key, Value>,
    CommonExposedRepo<Key, Value>,
    Table(tableName ?: "") {
    /** Column selected by itself for distinct key pages and used to sort those pages. */
    abstract val keyColumn: Column<*>
    /** Decodes a key from [keyColumn] alone, including when the query projects no other columns. */
    abstract val ResultRow.asKey: Key
    /** Identifies all rows belonging to the same list by their [asKey] value. */
    override val ResultRow.asId: Key
        get() = asKey
    /** Matches every occurrence of a value across all keys, consistently with [asObject]. */
    abstract val selectByValue: (Value) -> Op<Boolean>

    /** Counts all rows belonging to [k], including duplicate values. */
    override suspend fun count(k: Key): Long = transaction(database) { selectAll().where { selectById(k) }.count() }

    /** Counts value occurrences across all keys. The total for distinct keys is available from [keys]. */
    override suspend fun count(): Long = transaction(database) { selectAll().count() }

    /**
     * Counts matching rows before applying the limit and offset. For a reverse page, computes the slice
     * from the end and reverses only the rows in that slice.
     *
     * @return A page with the full value count for [k], including when the requested page is empty.
     */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> = transaction(database) {
        val query = selectAll().where { selectById(k) }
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

    /** Pages distinct keys in ascending or descending order and reports the total number of distinct keys. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = transaction(database) {
        select(keyColumn)
            .withDistinct()
            .selectPaginated(pagination, keyColumn, reversed) { it.asKey }
    }

    /** Filters by [v] before selecting, counting and paging distinct keys in [keyColumn] order. */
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

    /** Checks whether at least one row belongs to [k]. */
    override suspend fun contains(k: Key): Boolean = transaction(database) {
        selectAll().where { selectById(k) }.limit(1).any()
    }

    /** Checks whether a single row matches both the key and the value predicates. */
    override suspend fun contains(k: Key, v: Value): Boolean = transaction(database) {
        selectAll().where { selectById(k).and(selectByValue(v)) }.limit(1).any()
    }

    /**
     * Groups rows by key, preserving duplicates and reversing each list independently when [reverseLists] is true.
     */
    override suspend fun getAll(reverseLists: Boolean): Map<Key, List<Value>> = transaction(database) {
        val query = selectAll()
        query.asSequence().map { it.asKey to it.asObject }.groupBy { it.first }.mapValues {
            it.value.map { it.second }.optionallyReverse(reverse = reverseLists)
        }
    }

    /** Reads all matching rows in one query and reverses the resulting list if requested. */
    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> = transaction(database) {
        val query = selectAll().where { selectById(k) }
        query.map {
            it.asObject
        }.optionallyReverse(reverse = reversed)
    }
}
