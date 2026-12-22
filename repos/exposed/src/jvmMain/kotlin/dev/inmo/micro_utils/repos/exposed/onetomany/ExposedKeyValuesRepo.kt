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

typealias ExposedOneToManyKeyValueRepo1<Key, Value> = ExposedKeyValuesRepo<Key, Value>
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
    protected val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    override val onNewValue: Flow<Pair<Key, Value>>
        get() = _onNewValue
    protected val _onValueRemoved: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    override val onValueRemoved: Flow<Pair<Key, Value>>
        get() = _onValueRemoved
    protected val _onDataCleared: MutableSharedFlow<Key> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    override val onDataCleared: Flow<Key>
        get() = _onDataCleared

    /** Insert every supplied occurrence, including repeated values for the same key. */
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

    /** Delete every matching row and publish one removal per affected row after commit. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        transaction(db = database) {
            toRemove.flatMap { (k, values) ->
                values.flatMap { v ->
                    val deleted = deleteWhere {
                        keyColumn.eq(k).and(valueColumn.eq(v))
                    }
                    List(size = deleted) {
                        k to v
                    }
                }
            }
        }.forEach {
            _onValueRemoved.emit(value = it)
        }
    }

    override suspend fun removeWithValue(v: Value) {
        transaction(database) {
            val keys = selectAll().where { selectByValue(v) }.map { it.asKey }
            deleteWhere { selectByValue(v) }
            keys
        }.forEach {
            _onValueRemoved.emit(it to v)
        }
    }

    override suspend fun clear(k: Key) {
        transaction(database) {
            deleteWhere { keyColumn.eq(k) }
        }.also { _onDataCleared.emit(k) }
    }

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
