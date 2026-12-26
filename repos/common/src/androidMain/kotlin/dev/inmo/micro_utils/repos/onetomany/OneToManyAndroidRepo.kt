package dev.inmo.micro_utils.repos.onetomany

import android.database.Cursor
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.content.contentValuesOf
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

/** JSON codec used by the serializer factories. Decoding ignores unknown fields. */
private val internalSerialFormat = Json {
    ignoreUnknownKeys = true
}

/** Alternative name for the SQLite-backed [OneToManyAndroidRepo]. */
typealias KeyValuesAndroidRepo<Key, Value> = OneToManyAndroidRepo<Key, Value>

/**
 * Stores distinct values per key in insertion order. If an older table contains duplicate pairs,
 * reads use the first `_id` for each pair and removals delete all matching rows. Lookups compare
 * encoded strings, so equal keys and values must have consistent encodings. Construction creates
 * the table if missing.
 * Database operations use blocking transactions and publish changes after the transaction calls return.
 * Calls on this instance coordinate single-key operations by encoded key. Scans and multi-key writes
 * cover the table. Existing SQLite transactions retain control of isolation.
 *
 * @param tableName SQLite table for the encoded key-value pairs.
 * @param keyAsString Encodes a key for storage and comparison in the `id` column.
 * @param valueAsString Encodes a value for storage and comparison in the `value` column.
 * @param keyFromString Decodes a key written by [keyAsString].
 * @param valueFromString Decodes a value written by [valueAsString].
 * @param helper Opens the database containing [tableName].
 */
class OneToManyAndroidRepo<Key, Value>(
    private val tableName: String,
    private val keyAsString: Key.() -> String,
    private val valueAsString: Value.() -> String,
    private val keyFromString: String.() -> Key,
    private val valueFromString: String.() -> Value,
    private val helper: SQLiteOpenHelper
) : KeyValuesRepo<Key, Value> {
    /** Locks the count and page together, and releases writes before events reach collectors. */
    private val repoLocker = AndroidRepoLocker(helper = helper)

    /** Receives successfully inserted pairs after [add] and [set]. */
    private val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow()
    /** Reports each inserted pair once in insertion order, without replay. */
    override val onNewValue: Flow<Pair<Key, Value>> = _onNewValue.asSharedFlow()
    /** Receives each removed pair once, even when several rows matched. */
    private val _onValueRemoved: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow()
    /** Reports removals by [remove] and [removeWithValue]. Whole-list changes use [onDataCleared]. */
    override val onValueRemoved: Flow<Pair<Key, Value>> = _onValueRemoved.asSharedFlow()
    /** Receives keys whose previous rows were deleted together. */
    private val _onDataCleared = MutableSharedFlow<Key>()
    /** Reports previously populated keys cleared explicitly or during replacement by [set]. */
    override val onDataCleared: Flow<Key> = _onDataCleared.asSharedFlow()

    /** Text column holding the encoded key shared by all rows in a list. */
    private val idColumnName = "id"
    /** Key-only projection for distinct pages and value-based removals. */
    private val idColumnArray = arrayOf(idColumnName)
    /** Text column holding the encoded value. */
    private val valueColumnName = "value"
    /** Value-only projection for finding, counting and paging values under one key. */
    private val valueColumnArray = arrayOf(valueColumnName)

    init {
        helper.blockingWritableTransaction {
            createTable(
                tableName,
                internalId to internalIdType,
                idColumnName to ColumnType.Text.NOT_NULLABLE,
                valueColumnName to ColumnType.Text.NULLABLE
            )
        }
    }

    /**
     * Checks stored values and appends unseen pairs in the same transaction. Repeated values keep
     * their original positions. Rows for which SQLite returns `-1` are skipped when reporting
     * successful inserts and do not by themselves roll back the other rows.
     */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        val added = mutableListOf<Pair<Key, Value>>()
        repoLocker.blockingWrite(key = toAdd.keys.singleOrNull()?.keyAsString()) {
            for ((k, values) in toAdd) {
                if (values.isEmpty()) continue

                val encodedKey = k.keyAsString()
                val seen = mutableSetOf<String>()
                select(
                    table = tableName,
                    columns = valueColumnArray,
                    selection = "$idColumnName=?",
                    selectionArgs = arrayOf(encodedKey)
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        seen.add(element = cursor.getString(columnName = valueColumnName))
                    }
                }

                for (v in values) {
                    val encodedValue = v.valueAsString()
                    if (!seen.add(element = encodedValue)) continue

                    val rowId = insert(
                        tableName,
                        null,
                        contentValuesOf(
                            idColumnName to encodedKey,
                            valueColumnName to encodedValue
                        )
                    )
                    if (rowId != -1L) {
                        added.add(element = k to v)
                    }
                }
            }
        }
        added.forEach {
            _onNewValue.emit(value = it)
        }
    }

    /** Deletes the rows for [k] and emits one clear event only if at least one row was deleted. */
    override suspend fun clear(k: Key) {
        repoLocker.blockingWrite(key = k.keyAsString()) {
            delete(tableName, "$idColumnName=?", arrayOf(k.keyAsString()))
        }.also {
            if (it > 0) {
                _onDataCleared.emit(k)
            }
        }
    }

    /**
     * Replaces each list with its distinct values in first appearance order in one transaction.
     * An empty list removes the key. Insertion failure rolls back the batch before any events are
     * published. On success, emits previously populated keys through [onDataCleared], then each
     * replacement pair through [onNewValue].
     *
     * @throws SQLiteException if SQLite fails to insert a replacement row.
     */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        val (clearedKeys, inserted) = repoLocker.blockingWrite(key = toSet.keys.singleOrNull()?.keyAsString()) {
            toSet.mapNotNull { (k, _) ->
                if (delete(tableName, "$idColumnName=?", arrayOf(k.keyAsString())) > 0) {
                    k
                } else {
                    null
                }
            } to toSet.flatMap { (k, values) ->
                val encodedKey = k.keyAsString()
                val seen = mutableSetOf<String>()
                values.mapNotNull { v ->
                    val encodedValue = v.valueAsString()
                    if (!seen.add(element = encodedValue)) return@mapNotNull null

                    val rowId = insertOrThrow(
                        tableName,
                        null,
                        contentValuesOf(
                            idColumnName to encodedKey,
                            valueColumnName to encodedValue
                        )
                    )
                    if (rowId == -1L) {
                        throw SQLiteException("Replacement row was not inserted into $tableName")
                    }

                    k to v
                }
            }
        }
        clearedKeys.forEach {
            _onDataCleared.emit(value = it)
        }
        inserted.forEach {
            _onNewValue.emit(value = it)
        }
    }

    /** Tests for a row with the encoded key [k] using a one-row limit. */
    override suspend fun contains(k: Key): Boolean = repoLocker.blockingRead(key = k.keyAsString()) {
        select(tableName, selection = "$idColumnName=?", selectionArgs = arrayOf(k.keyAsString()), limit = firstPageWithOneElementPagination.limitClause()).use {
            it.count > 0
        }
    }

    /** Checks for a single row matching the encoded forms of both [k] and [v]. */
    override suspend fun contains(k: Key, v: Value): Boolean = repoLocker.blockingRead(key = k.keyAsString()) {
        select(
            tableName,
            selection = "$idColumnName=? AND $valueColumnName=?",
            selectionArgs = arrayOf(k.keyAsString(), v.valueAsString()),
            limit = FirstPagePagination(1).limitClause()
        ).use {
            it.count > 0
        }
    }

    /** Counts each distinct encoded pair, including equal values under different keys. */
    override suspend fun count(): Long = repoLocker.blockingRead {
        selectDistinct(
            table = tableName,
            columns = arrayOf(
                idColumnName,
                valueColumnName
            )
        ).use {
            it.count
        }
    }.toLong()

    /** Counts distinct values for the encoded [key] while the caller holds its read lock. */
    private fun countDistinctValues(key: String): Long = helper.blockingReadableTransaction {
        selectDistinct(
            table = tableName,
            columns = valueColumnArray,
            selection = "$idColumnName=?",
            selectionArgs = arrayOf(key),
        ).use {
            it.count
        }
    }.toLong()

    /** Counts each value under [k] once, even when several legacy rows match. */
    override suspend fun count(k: Key): Long {
        val key = k.keyAsString()
        return repoLocker.read(key = key) {
            countDistinctValues(key = key)
        }
    }

    /**
     * Orders distinct values by their earliest row ID under [k], reversing that order before
     * paging when requested. Pages beyond the end skip the second query and retain the total.
     */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> = repoLocker.read(key = k.keyAsString()) {
        val count = countDistinctValues(key = k.keyAsString())
        if (pagination.firstIndex >= count) {
            return@read emptyList<Value>().createPaginationResult(
                pagination,
                count
            )
        }
        helper.blockingReadableTransaction {
            select(
                table = tableName,
                columns = valueColumnArray,
                selection = "$idColumnName=?",
                selectionArgs = arrayOf(k.keyAsString()),
                groupBy = valueColumnName,
                orderBy = if (reversed) "MIN($internalId) DESC" else "MIN($internalId) ASC",
                limit = pagination.limitClause()
            ).use { c ->
                mutableListOf<Value>().also {
                    if (c.moveToFirst()) {
                        do {
                            it.add(c.getString(valueColumnName).valueFromString())
                        } while (c.moveToNext())
                    }
                }
            }
        }.createPaginationResult(
            pagination,
            count
        )
    }

    /** Keeps all pages for one encoded key in the same read transaction. */
    override suspend fun getAll(
        k: Key,
        reversed: Boolean,
    ): List<Value> = repoLocker.readTransaction(key = k.keyAsString()) {
        super<KeyValuesRepo>.getAll(
            k = k,
            reversed = reversed,
        )
    }

    /** Holds a table read lock through key enumeration and all value pages. */
    override suspend fun getAll(reverseLists: Boolean): Map<Key, List<Value>> = repoLocker.readTransaction {
        super<KeyValuesRepo>.getAll(reverseLists = reverseLists)
    }

    /** Reads a page from the distinct key cursor, reversing positions before applying the page bounds. */
    private fun Cursor.keyPage(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> {
        val total = count
        val pageSize = (total - pagination.firstIndex).coerceIn(
            minimumValue = 0,
            maximumValue = pagination.size
        )

        return List(size = pageSize) { offset ->
            val index = pagination.firstIndex + offset
            check(value = moveToPosition(if (reversed) total - index - 1 else index))
            getString(columnName = idColumnName).keyFromString()
        }.createPaginationResult(
            pagination = pagination,
            commonObjectsNumber = total.toLong()
        )
    }

    /** Pages distinct keys in cursor order, traversing from the end when [reversed] is true. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = repoLocker.blockingRead {
        selectDistinct(
            tableName,
            idColumnArray
        ).use { cursor ->
            cursor.keyPage(
                pagination = pagination,
                reversed = reversed
            )
        }
    }

    /** Filters by the encoded [v] before paging and counting distinct matching keys. */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = repoLocker.blockingRead {
        selectDistinct(
            tableName,
            idColumnArray,
            selection = "$valueColumnName=?",
            selectionArgs = arrayOf(v.valueAsString())
        ).use { cursor ->
            cursor.keyPage(
                pagination = pagination,
                reversed = reversed
            )
        }
    }

    /**
     * Finds and deletes every matching list under one table lock. Publish a single clear event
     * per key after the transaction succeeds, including keys containing repeated matches.
     */
    override suspend fun clearWithValue(v: Value) {
        val cleared = repoLocker.blockingWrite {
            val keys = selectDistinct(
                table = tableName,
                columns = idColumnArray,
                selection = "$valueColumnName=?",
                selectionArgs = arrayOf(v.valueAsString()),
            ).use { cursor ->
                cursor.map { row ->
                    row.getString(columnName = idColumnName)
                }
            }
            keys.map { key ->
                delete(
                    tableName,
                    "$idColumnName=?",
                    arrayOf(key),
                )
                key.keyFromString()
            }
        }

        for (key in cleared) {
            _onDataCleared.emit(key)
        }
    }

    /** Deletes all rows for each requested pair and emits the pair once if any row matched. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        repoLocker.blockingWrite(key = toRemove.keys.singleOrNull()?.keyAsString()) {
            toRemove.flatMap { (k, vs) ->
                val encodedKey = k.keyAsString()
                vs.distinct().mapNotNull { v ->
                    val deleted = delete(
                        tableName,
                        "$idColumnName=? AND $valueColumnName=?",
                        arrayOf(
                            encodedKey,
                            v.valueAsString()
                        )
                    )
                    if (deleted > 0) k to v else null
                }
            }
        }.forEach {
            _onValueRemoved.emit(value = it)
        }
    }

    /**
     * Reads each matching key once and deletes all rows for [v] in the same transaction.
     * Emits each removed pair while preserving other values under the same keys.
     */
    override suspend fun removeWithValue(v: Value) {
        repoLocker.blockingWrite {
            val keys = selectDistinct(
                table = tableName,
                columns = idColumnArray,
                selection = "$valueColumnName=?",
                selectionArgs = arrayOf(v.valueAsString())
            ).use { cursor ->
                cursor.map { row ->
                    row.getString(columnName = idColumnName).keyFromString()
                }
            }

            delete(
                tableName,
                "$valueColumnName=?",
                arrayOf(v.valueAsString())
            )
            keys
        }.forEach { k ->
            _onValueRemoved.emit(value = k to v)
        }
    }
}

/**
 * Encodes keys and values as JSON with [keySerializer] and [valueSerializer]. Decoding tolerates
 * unknown fields, while lookups compare the exact JSON strings stored in [tableName].
 */
fun <Key, Value> OneToManyAndroidRepo(
    tableName: String,
    keySerializer: KSerializer<Key>,
    valueSerializer: KSerializer<Value>,
    helper: SQLiteOpenHelper
) = OneToManyAndroidRepo(
    tableName,
    { internalSerialFormat.encodeToString(keySerializer, this) },
    { internalSerialFormat.encodeToString(valueSerializer, this) },
    { internalSerialFormat.decodeFromString(keySerializer, this) },
    { internalSerialFormat.decodeFromString(valueSerializer, this) },
    helper
)

/** Creates a [OneToManyAndroidRepo] using the supplied serializers for JSON storage in [tableName]. */
fun <Key, Value> KeyValuesAndroidRepo(
    tableName: String,
    keySerializer: KSerializer<Key>,
    valueSerializer: KSerializer<Value>,
    helper: SQLiteOpenHelper
) = OneToManyAndroidRepo(tableName, keySerializer, valueSerializer, helper)
