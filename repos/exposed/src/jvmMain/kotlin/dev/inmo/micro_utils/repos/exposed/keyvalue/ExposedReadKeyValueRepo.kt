package dev.inmo.micro_utils.repos.exposed.keyvalue

import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.exposed.*
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database

/**
 * Initializes a two-column Exposed table on construction and reads keys and values directly from its rows.
 * The composite [primaryKey] enforces uniqueness of pairs. Writers must maintain one row per key.
 *
 * @param database Database in which to initialize and query the table.
 * @param keyColumnAllocator Declares the column used for key comparisons and page ordering.
 * @param valueColumnAllocator Declares the column used to store and compare values.
 * @param tableName SQL table name, derived by Exposed when omitted.
 */
open class ExposedReadKeyValueRepo<Key, Value>(
    database: Database,
    keyColumnAllocator: ColumnAllocator<Key>,
    valueColumnAllocator: ColumnAllocator<Value>,
    tableName: String? = null
) : ReadKeyValueRepo<Key, Value>, ExposedRepo, AbstractExposedReadKeyValueRepo<Key, Value>(database, tableName) {

    /** Stores the identifier and determines the order of both key and value pages. */
    override val keyColumn: Column<Key> = keyColumnAllocator()
    /** Stores the value used for reverse lookups by [selectByValue]. */
    val valueColumn: Column<Value> = valueColumnAllocator()
    /** Reads the key directly from [keyColumn]. */
    override val ResultRow.asKey: Key
        get() = get(keyColumn)
    /** Matches [valueColumn] using SQL equality. */
    override val selectByValue: (Value) -> Op<Boolean> = { valueColumn.eq(it) }
    /** Reads the stored value directly from [valueColumn]. */
    override val ResultRow.asObject: Value
        get() = get(valueColumn)
    /** Matches [keyColumn] using SQL equality. */
    override val selectById: (Key) -> Op<Boolean> = { keyColumn.eq(it) }
    /** Combines [keyColumn] and [valueColumn], allowing different values for the same key at the schema level. */
    override val primaryKey: Table.PrimaryKey
        get() = PrimaryKey(keyColumn, valueColumn)

    init { initTable() }
}
