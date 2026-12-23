package dev.inmo.micro_utils.repos.exposed.keyvalue

import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.exposed.*
import dev.inmo.micro_utils.repos.exposed.utils.selectPaginated
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * Reads one row per key from an Exposed table. Subclasses supply the columns, row decoders and SQL
 * predicates. Key and value pages both sort by [keyColumn] so that equal page requests correspond.
 *
 * @param database Database used for the read transactions.
 * @param tableName SQL table name, derived by Exposed when omitted.
 */
abstract class AbstractExposedReadKeyValueRepo<Key, Value>(
    /** Runs the key predicates, value lookups and page counts against this database. */
    override val database: Database,
    tableName: String? = null
) : ReadKeyValueRepo<Key, Value>,
    CommonExposedRepo<Key, Value>,
    Table(tableName ?: "") {
    /** Column that defines page order and identifies inserted keys in writable subclasses. */
    abstract val keyColumn: Column<*>

    /** Decodes the key that [selectById] must match for this row. */
    abstract val ResultRow.asKey: Key
    /** Uses the decoded [asKey] as the row identifier. */
    override val ResultRow.asId: Key
        get() = asKey
    /** Builds a predicate matching the rows that [asObject] decodes as the supplied value. */
    abstract val selectByValue: (Value) -> Op<Boolean>

    /** Decodes the first row matching [k] or returns `null` if no row matches. */
    override suspend fun get(k: Key): Value? = transaction(database) {
        selectAll().where { selectById(k) }.limit(1).firstOrNull() ?.asObject
    }

    /** Tests for a row matching [key] without decoding its value. */
    override suspend fun contains(key: Key): Boolean = transaction(database) {
        selectAll().where { selectById(key) }.limit(1).any()
    }

    /** Decodes all rows into a map in one transaction. The last row wins if a key occurs more than once. */
    override suspend fun getAll(): Map<Key, Value> = transaction(database) { selectAll().associate { it.asKey to it.asObject } }

    /** Counts rows in [selectAll], assuming one row per key. */
    override suspend fun count(): Long = transaction(database) { selectAll().count() }

    /** Counts all rows and pages their keys in ascending order, descending when [reversed] is true. */
    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<Key> = transaction(database) {
        selectAll().selectPaginated(
            pagination,
            keyColumn,
            reversed
        ) {
            it.asKey
        }
    }

    /** Filters rows with [selectByValue] before counting and paging the keys in [keyColumn] order. */
    override suspend fun keys(v: Value, pagination: Pagination, reversed: Boolean): PaginationResult<Key> = transaction(database) {
        selectAll().where { selectByValue(v) }.selectPaginated(
            pagination,
            keyColumn,
            reversed
        ) {
            it.asKey
        }
    }

    /** Pages values in the same key order as [keys], descending when [reversed] is true. */
    override suspend fun values(pagination: Pagination, reversed: Boolean): PaginationResult<Value> = transaction(database) {
        selectAll().selectPaginated(
            pagination,
            keyColumn,
            reversed
        ) {
            it.asObject
        }
    }
}
