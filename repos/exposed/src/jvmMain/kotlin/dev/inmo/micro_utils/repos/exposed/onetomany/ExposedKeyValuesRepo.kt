package dev.inmo.micro_utils.repos.exposed.onetomany

import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.exposed.ColumnAllocator
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/** Alternative name for the writable one-to-many [ExposedKeyValuesRepo]. */
typealias ExposedOneToManyKeyValueRepo1<Key, Value> = ExposedKeyValuesRepo<Key, Value>
/**
 * Stores each occurrence as a separate key-value row. The inherited [set] skips unchanged lists,
 * clears each changed key and then calls [add] for the nonempty replacements. These steps use separate
 * transactions, so an insertion failure can leave the affected keys cleared. The schema must allow
 * duplicate pairs.
 *
 * @param database Database in which to initialize and query the table.
 * @param keyColumnAllocator Declares the column used for key comparisons and page ordering.
 * @param valueColumnAllocator Declares the column used to store and compare values.
 * @param tableName SQL table name, derived by Exposed when omitted.
 * @param flowsExtraBufferCapacity Extra events each change flow can buffer for slow collectors.
 * @param flowsBufferOverflow Policy applied when a change flow's buffer fills up.
 */
open class ExposedKeyValuesRepo<Key, Value>(
    database: Database,
    keyColumnAllocator: ColumnAllocator<Key>,
    valueColumnAllocator: ColumnAllocator<Value>,
    tableName: String? = null,
    flowsExtraBufferCapacity: Int = Int.MAX_VALUE,
    flowsBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND
) : KeyValuesRepo<Key, Value>, ExposedReadKeyValuesRepo<Key, Value>(
    database,
    keyColumnAllocator,
    valueColumnAllocator,
    tableName
) {
    /** Receives inserted pairs, including duplicate occurrences. */
    protected val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Publishes one event per inserted occurrence, without replay. */
    override val onNewValue: Flow<Pair<Key, Value>>
        get() = _onNewValue
    /** Receives individual removals, preserving repeated key-value pairs. */
    protected val _onValueRemoved: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Reports individually removed occurrences and the matching occurrences from [clearWithValue]. */
    override val onValueRemoved: Flow<Pair<Key, Value>>
        get() = _onValueRemoved
    /** Receives a key when its whole list is cleared. */
    protected val _onDataCleared: MutableSharedFlow<Key> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Reports keys cleared by [clear], [clearWithValue] and the clear step of [set]. */
    override val onDataCleared: Flow<Key>
        get() = _onDataCleared

    /**
     * Inserts one row per occurrence in list order within a transaction. Reports each successful insert
     * through [onNewValue] after the transaction returns.
     */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        transaction (database) {
            toAdd.keys.flatMap { k ->
                toAdd[k] ?.mapNotNull { v ->
                    val insertResult = insert {
                        it[keyColumn] = k
                        it[valueColumn] = v
                    }
                    if (insertResult.insertedCount > 0) {
                        k to v
                    } else {
                        null
                    }
                } ?: emptyList()
            }
        }.forEach { _onNewValue.emit(it) }
    }

    /** Deletes every row for each supplied pair and emits it once per affected row. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        transaction(database) {
            toRemove.flatMap { (k, values) ->
                values.flatMap { v ->
                    val deleted = deleteWhere { keyColumn.eq(k).and(valueColumn.eq(v)) }
                    List(size = deleted) {
                        k to v
                    }
                }
            }
        }.forEach {
            _onValueRemoved.emit(it)
        }
    }

    /** Captures one key per matching row, deletes only rows containing [v] and reports each removed pair. */
    override suspend fun removeWithValue(v: Value) {
        transaction(database) {
            val keys = selectAll().where { selectByValue(v) }.map { it.asKey }
            deleteWhere { selectByValue(v) }
            keys
        }.forEach {
            _onValueRemoved.emit(it to v)
        }
    }

    /** Deletes all rows for [k] and emits [onDataCleared] even if the key had no rows. */
    override suspend fun clear(k: Key) {
        transaction(database) {
            deleteWhere { keyColumn.eq(k) }
        }.also { _onDataCleared.emit(k) }
    }

    /**
     * Finds all keys containing [v] and deletes every row for those keys. For each key, emits only the
     * occurrences of [v] through [onValueRemoved], then emits the key through [onDataCleared].
     */
    override suspend fun clearWithValue(v: Value) {
        transaction(database) {
            val toClear = selectAll().where { selectByValue(v) }
                .asSequence()
                .map { it.asKey to it.asObject }
                .groupBy { it.first }
                .mapValues { it.value.map { it.second } }
            deleteWhere { keyColumn.inList(toClear.keys) }
            toClear
        }.forEach {
            it.value.forEach { v ->
                _onValueRemoved.emit(it.key to v)
            }
            _onDataCleared.emit(it.key)
        }
    }
}
