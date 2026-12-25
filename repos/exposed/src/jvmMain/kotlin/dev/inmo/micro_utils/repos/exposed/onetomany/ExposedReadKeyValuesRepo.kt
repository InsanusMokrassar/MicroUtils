package dev.inmo.micro_utils.repos.exposed.onetomany

import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import dev.inmo.micro_utils.repos.exposed.*
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database

/** Alternative name for the read-only [ExposedReadKeyValuesRepo]. */
typealias ExposedReadOneToManyKeyValueRepo<Key, Value> = ExposedReadKeyValuesRepo<Key, Value>

/**
 * Initializes a two-column Exposed table on construction. Repeated rows in existing tables count
 * as one pair. Key pages sort by [keyColumn], while value lists use database row order without
 * an explicit `ORDER BY`.
 *
 * @param database Database in which to initialize and query the table.
 * @param keyColumnAllocator Declares the column used for key comparisons and page ordering.
 * @param valueColumnAllocator Declares the column used to store and compare values.
 * @param tableName SQL table name, derived by Exposed when omitted.
 */
open class ExposedReadKeyValuesRepo<Key, Value>(
    /** Hosts the table initialized by this wrapper and read by the underlying repository. */
    override val database: Database,
    keyColumnAllocator: ColumnAllocator<Key>,
    valueColumnAllocator: ColumnAllocator<Value>,
    tableName: String? = null
) : ReadKeyValuesRepo<Key, Value>, ExposedRepo, AbstractExposedReadKeyValuesRepo<Key, Value>(database, tableName) {
    /** Use SQL DISTINCT for the direct key and value mapping unless a subclass adds more columns. */
    internal override val distinctRowsAreDistinctPairs: Boolean
        get() = columns.size == 2

    /** Groups rows into lists and orders distinct key pages. */
    override val keyColumn: Column<Key> = keyColumnAllocator()
    /** Reads [keyColumn] from full rows and distinct key projections. */
    override val ResultRow.asKey: Key
        get() = get(keyColumn)
    /** Matches every row whose [valueColumn] equals the requested value. */
    override val selectByValue: (Value) -> Op<Boolean> = { valueColumn.eq(it) }
    /** Reads the stored value directly from [valueColumn]. */
    override val ResultRow.asObject: Value
        get() = get(valueColumn)
    /** Matches all rows with the supplied key in [keyColumn]. */
    override val selectById: (Key) -> Op<Boolean> = { keyColumn.eq(it) }
    /** Stores one element of the list associated with the row's key. */
    val valueColumn: Column<Value> = valueColumnAllocator()

    init { initTable() }
}
