package dev.inmo.micro_utils.repos.exposed.onetomany

import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.optionallyReverse
import dev.inmo.micro_utils.pagination.utils.paginate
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
 * Reads each value once per key, at its first position in [selectAll] row order. Custom mappings
 * can decode different rows to the same value, so the default counts and pages decoded values.
 * Key pages select distinct keys in [keyColumn] order. The default value query has no explicit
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
    /** Matches every row encoding a value across all keys, consistently with [asObject]. */
    abstract val selectByValue: (Value) -> Op<Boolean>

    /** Whether SQL DISTINCT on the projected columns identifies exactly one row per decoded pair. */
    internal open val distinctRowsAreDistinctPairs: Boolean = false

    /** Counts distinct values belonging to [k], including on tables with repeated rows. */
    override suspend fun count(k: Key): Long = transaction(db = database) {
        val rows = selectAll().where(predicate = selectById(k))
        if (distinctRowsAreDistinctPairs) {
            rows.withDistinct().count()
        } else {
            rows.asSequence().distinctBy {
                it.asObject
            }.count().toLong()
        }
    }

    /** Counts each key-value pair once. A value under two keys contributes twice. */
    override suspend fun count(): Long = transaction(db = database) {
        val rows = selectAll()
        if (distinctRowsAreDistinctPairs) {
            rows.withDistinct().count()
        } else {
            rows.asSequence().distinctBy {
                it.asKey to it.asObject
            }.count().toLong()
        }
    }

    /**
     * Selects distinct values before reversing or paging. For direct column mappings SQL counts and
     * slices the distinct rows, so a reverse page only needs to reverse the selected slice.
     *
     * @return A page with the full value count for [k], including when the requested page is empty.
     */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> = transaction(db = database) {
        val query = selectAll().where(predicate = selectById(k))
        if (!distinctRowsAreDistinctPairs) {
            return@transaction query.asSequence().map {
                it.asObject
            }.distinct().toList().paginate(
                with = pagination,
                reversed = reversed,
            )
        }

        query.withDistinct()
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

    /** Groups distinct values by key and reverses each list independently when [reverseLists] is true. */
    override suspend fun getAll(reverseLists: Boolean): Map<Key, List<Value>> = transaction(db = database) {
        selectAll().groupBy(
            keySelector = {
                it.asKey
            },
            valueTransform = {
                it.asObject
            },
        ).mapValues {
            it.value.distinct().optionallyReverse(reverse = reverseLists)
        }
    }

    /** Reads the first occurrence of each value under [k] and optionally reverses that list. */
    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> = transaction(db = database) {
        selectAll().where(predicate = selectById(k)).asSequence().map {
            it.asObject
        }.distinct().toList().optionallyReverse(reverse = reversed)
    }
}
