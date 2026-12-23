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
 * Stores each occurrence as a separate SQLite row with an auto-incremented `_id`. Value pages use
 * this ID to preserve insertion order, including duplicates. Lookups compare encoded strings, so
 * equal keys and values must have consistent encodings. Construction creates the table if missing.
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
    /** Reports each new occurrence in insertion order, including duplicates, without replay. */
    override val onNewValue: Flow<Pair<Key, Value>> = _onNewValue.asSharedFlow()
    /** Receives one pair for each individual occurrence removed. */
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
    /** Text column holding one encoded value occurrence. */
    private val valueColumnName = "value"
    /** Value-only projection for counting and paging the rows under one key. */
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
     * Inserts each occurrence in list order. Rows for which SQLite returns `-1` are skipped when reporting
     * successful inserts and do not by themselves roll back the other rows.
     */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        val added = mutableListOf<Pair<Key, Value>>()
        repoLocker.blockingWrite(key = toAdd.keys.singleOrNull()?.keyAsString()) {
            for ((k, values) in toAdd) {
                values.forEach { v ->
                    insert(
                        tableName,
                        null,
                        contentValuesOf(
                            idColumnName to k.keyAsString(),
                            valueColumnName to v.valueAsString()
                        )
                    ).also {
                        if (it != -1L) {
                            added.add(k to v)
                        }
                    }
                }
            }
        }
        added.forEach { _onNewValue.emit(it) }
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
     * Deletes the previous rows and inserts each replacement list in one transaction. An empty list removes
     * the key. Insertion failure rolls back the batch before any events are published. On success, emits
     * the affected keys that had rows through [onDataCleared], then all new pairs through [onNewValue].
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
                values.map { v ->
                    val encodedValue = v.valueAsString()
                    val rowId = insertOrThrow(
                        tableName,
                        null,
                        contentValuesOf(idColumnName to encodedKey, valueColumnName to encodedValue)
                    )
                    if (rowId == -1L) {
                        throw SQLiteException("Replacement row was not inserted into $tableName")
                    }

                    k to v
                }
            }
        }
        clearedKeys.forEach { _onDataCleared.emit(it) }
        inserted.forEach { newPair -> _onNewValue.emit(newPair) }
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

    /** Returns the full cursor count, including repeated occurrences under every key. */
    override suspend fun count(): Long = repoLocker.blockingRead {
        select(
            tableName
        ).use {
            it.count
        }
    }.toLong()

    /** Counts rows matching the encoded key [k], including duplicates. */
    override suspend fun count(k: Key): Long {
        val key = k.keyAsString()
        return repoLocker.read(key = key) {
            countRows(key = key)
        }
    }

    /** Counts rows with [key] while the calling method holds its read lock. */
    private fun countRows(key: String): Long = helper.blockingReadableTransaction {
        select(
            table = tableName,
            columns = valueColumnArray,
            selection = "$idColumnName=?",
            selectionArgs = arrayOf(key),
        ).use {
            it.count
        }
    }.toLong()

    /**
     * Counts the rows for [k] first, then reads the requested slice in a separate transaction ordered by
     * ascending or descending `_id`. Pages beyond the end skip the second query and retain the total count.
     */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> = repoLocker.read(key = k.keyAsString()) {
        val count = countRows(key = k.keyAsString())
        if (pagination.firstIndex >= count) {
            return@read emptyList<Value>().createPaginationResult(
                pagination,
                count
            )
        }
        helper.blockingReadableTransaction {
            select(
                tableName,
                valueColumnArray,
                selection = "$idColumnName=?",
                selectionArgs = arrayOf(k.keyAsString()),
                orderBy = if (reversed) "$internalId DESC" else "$internalId ASC",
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

    /** Deletes every occurrence of each requested pair and emits the pair once per deleted row. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        repoLocker.blockingWrite(key = toRemove.keys.singleOrNull()?.keyAsString()) {
            toRemove.flatMap { (k, vs) ->
                vs.flatMap { v ->
                    val deleted = delete(tableName, "$idColumnName=? AND $valueColumnName=?", arrayOf(k.keyAsString(), v.valueAsString()))
                    List(size = deleted) {
                        k to v
                    }
                }
            }
        }.forEach {
            _onValueRemoved.emit(it)
        }
    }

    /**
     * Reads and decodes one key per occurrence of [v], then deletes matching rows across all keys in
     * the same transaction. Emits each removed pair while preserving other values under the same keys.
     */
    override suspend fun removeWithValue(v: Value) {
        repoLocker.blockingWrite {
            val keys = select(tableName, idColumnArray, "$valueColumnName=?", arrayOf(v.valueAsString())).use { cursor ->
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
            _onValueRemoved.emit(k to v)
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
