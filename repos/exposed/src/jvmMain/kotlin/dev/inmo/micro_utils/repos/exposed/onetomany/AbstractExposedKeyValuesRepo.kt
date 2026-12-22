package dev.inmo.micro_utils.repos.exposed.onetomany

import dev.inmo.micro_utils.repos.KeyValuesRepo
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

abstract class AbstractExposedKeyValuesRepo<Key, Value>(
    override val database: Database,
    tableName: String? = null,
    flowsExtraBufferCapacity: Int = Int.MAX_VALUE,
    flowsBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND
) : KeyValuesRepo<Key, Value>, AbstractExposedReadKeyValuesRepo<Key, Value>(
    database,
    tableName
) {
    protected val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    override val onNewValue: Flow<Pair<Key, Value>>
        get() = _onNewValue.asSharedFlow()
    protected val _onValueRemoved: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    override val onValueRemoved: Flow<Pair<Key, Value>>
        get() = _onValueRemoved.asSharedFlow()
    protected val _onDataCleared: MutableSharedFlow<Key> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    override val onDataCleared: Flow<Key>
        get() = _onDataCleared.asSharedFlow()

    protected abstract fun insert(k: Key, v: Value, it: UpdateBuilder<Int>)

    /** Insert every supplied occurrence, including repeated values for the same key. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        transaction(database) {
            toAdd.keys.flatMap { k ->
                toAdd[k] ?.mapNotNull { v ->
                    val insertResult = insert {
                        insert(k, v, it)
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

    /** Insert all values in each replacement list, retaining repetitions. Keys mapped to empty lists are only deleted. */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        if (toSet.isEmpty()) return
        val prepreparedData = toSet.flatMap { (k, vs) ->
            vs.map { v ->
                k to v
            }
        }

        val (oldObjects, insertedResults) = transaction(database) {
            val oldObjects = selectAll().where { selectByIds(toSet.keys.toList()) }.map { it.asKey to it.asObject }

            deleteWhere {
                selectByIds(toSet.keys.toList())
            }
            val inserted = batchInsert(
                prepreparedData,
            ) { (k, v) ->
                insert(k, v, this)
            }.map {
                it.asKey to it.asObject
            }
            oldObjects to inserted
        }

        val remaining = insertedResults.groupingBy {
            it
        }.eachCount().toMutableMap()
        oldObjects.forEach { pair ->
            val count = remaining[pair] ?: 0
            if (count > 0) {
                remaining[pair] = count - 1
            } else {
                _onValueRemoved.emit(value = pair)
            }
        }
        insertedResults.forEach {
            _onNewValue.emit(value = it)
        }
    }

    /** Delete every matching row and publish one removal per affected row after commit. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        transaction(db = database) {
            toRemove.flatMap { (k, values) ->
                values.flatMap { v ->
                    val deleted = deleteWhere {
                        selectById(k).and(selectByValue(v))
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

    override suspend fun clear(k: Key) {
        transaction(database) {
            deleteWhere { selectById(k) }
        }.also { _onDataCleared.emit(k) }
    }
}
