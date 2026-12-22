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

private val internalSerialFormat = Json {
    ignoreUnknownKeys = true
}

typealias KeyValuesAndroidRepo<Key, Value> = OneToManyAndroidRepo<Key, Value>

class OneToManyAndroidRepo<Key, Value>(
    private val tableName: String,
    private val keyAsString: Key.() -> String,
    private val valueAsString: Value.() -> String,
    private val keyFromString: String.() -> Key,
    private val valueFromString: String.() -> Value,
    private val helper: SQLiteOpenHelper
) : KeyValuesRepo<Key, Value> {
    private val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow()
    override val onNewValue: Flow<Pair<Key, Value>> = _onNewValue.asSharedFlow()
    private val _onValueRemoved: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow()
    override val onValueRemoved: Flow<Pair<Key, Value>> = _onValueRemoved.asSharedFlow()
    private val _onDataCleared = MutableSharedFlow<Key>()
    override val onDataCleared: Flow<Key> = _onDataCleared.asSharedFlow()

    private val idColumnName = "id"
    private val idColumnArray = arrayOf(idColumnName)
    private val valueColumnName = "value"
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

    /** Insert one row per occurrence and publish successful additions after the transaction. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        val added = mutableListOf<Pair<Key, Value>>()
        helper.blockingWritableTransaction {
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

    override suspend fun clear(k: Key) {
        helper.blockingWritableTransaction {
            delete(tableName, "$idColumnName=?", arrayOf(k.keyAsString()))
        }.also {
            if (it > 0) {
                _onDataCleared.emit(k)
            }
        }
    }

    /**
     * Replaces the supplied keys in one transaction, keeping all occurrences in input order.
     * An empty replacement removes the key. Changes are emitted after commit.
     * @throws SQLiteException if an insert fails, rolling back the entire replacement.
     */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        val (clearedKeys, inserted) = helper.blockingWritableTransaction {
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
        clearedKeys.forEach { _onDataCleared.emit(it) }
        inserted.forEach { newPair -> _onNewValue.emit(newPair) }
    }

    override suspend fun contains(k: Key): Boolean = helper.blockingReadableTransaction {
        select(tableName, selection = "$idColumnName=?", selectionArgs = arrayOf(k.keyAsString()), limit = firstPageWithOneElementPagination.limitClause()).use {
            it.count > 0
        }
    }

    override suspend fun contains(k: Key, v: Value): Boolean = helper.blockingReadableTransaction {
        select(
            tableName,
            selection = "$idColumnName=? AND $valueColumnName=?",
            selectionArgs = arrayOf(k.keyAsString(), v.valueAsString()),
            limit = FirstPagePagination(1).limitClause()
        ).use {
            it.count > 0
        }
    }

    override suspend fun count(): Long = helper.blockingReadableTransaction {
        select(
            tableName
        ).use {
            it.count
        }
    }.toLong()

    /** Counts every stored row for [k], including repeated values returned by [get]. */
    override suspend fun count(k: Key): Long = helper.blockingReadableTransaction {
        select(
            table = tableName,
            columns = valueColumnArray,
            selection = "$idColumnName=?",
            selectionArgs = arrayOf(k.keyAsString())
        ).use {
            it.count
        }
    }.toLong()

    /** Order rows by their insertion ID before applying the same page bounds in either direction. */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> = count(k).let { count ->
        if (pagination.firstIndex >= count) {
            return@let emptyList<Value>().createPaginationResult(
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

    /** Pages distinct keys and counts each key once regardless of the number of stored values. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = helper.blockingReadableTransaction {
        selectDistinct(
            table = tableName,
            columns = idColumnArray
        ).use { cursor ->
            cursor.keyPage(
                pagination = pagination,
                reversed = reversed
            )
        }
    }

    /** Computes the page and total from distinct keys containing [v]. */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = helper.blockingReadableTransaction {
        selectDistinct(
            table = tableName,
            columns = idColumnArray,
            selection = "$valueColumnName=?",
            selectionArgs = arrayOf(v.valueAsString())
        ).use { cursor ->
            cursor.keyPage(
                pagination = pagination,
                reversed = reversed
            )
        }
    }

    /** Publish one removal for each deleted row, including equal rows belonging to the same key. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        helper.blockingWritableTransaction {
            toRemove.flatMap { (k, values) ->
                values.flatMap { v ->
                    val deleted = delete(
                        tableName,
                        "$idColumnName=? AND $valueColumnName=?",
                        arrayOf(
                            k.keyAsString(),
                            v.valueAsString()
                        )
                    )
                    List(size = deleted) {
                        k to v
                    }
                }
            }
        }.forEach {
            _onValueRemoved.emit(value = it)
        }
    }

    /** Remove all occurrences of [v] and report the decoded key of each deleted row after commit. */
    override suspend fun removeWithValue(v: Value) {
        helper.blockingWritableTransaction {
            val keys = select(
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
            _onValueRemoved.emit(k to v)
        }
    }
}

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

fun <Key, Value> KeyValuesAndroidRepo(
    tableName: String,
    keySerializer: KSerializer<Key>,
    valueSerializer: KSerializer<Value>,
    helper: SQLiteOpenHelper
) = OneToManyAndroidRepo(tableName, keySerializer, valueSerializer, helper)
