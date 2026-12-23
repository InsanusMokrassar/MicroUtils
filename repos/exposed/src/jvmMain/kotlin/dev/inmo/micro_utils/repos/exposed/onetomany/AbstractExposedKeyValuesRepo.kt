package dev.inmo.micro_utils.repos.exposed.onetomany

import dev.inmo.micro_utils.pagination.utils.doAllWithCurrentPaging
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

/**
 * Stores a row for each value using a subclass-defined [insert] mapping. The table must accept duplicate
 * pairs. Each batch of additions, replacements or removals runs in one transaction.
 * [clearWithValue] clears each matching key separately.
 *
 * @param database Database used for all reads and writes.
 * @param tableName SQL table name, derived by Exposed when omitted.
 * @param flowsExtraBufferCapacity Extra events each change flow can buffer for slow collectors.
 * @param flowsBufferOverflow Policy applied when a change flow's buffer fills up.
 */
abstract class AbstractExposedKeyValuesRepo<Key, Value>(
    /** Runs list mutations against the same table and database used by the inherited reads. */
    override val database: Database,
    tableName: String? = null,
    flowsExtraBufferCapacity: Int = Int.MAX_VALUE,
    flowsBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND
) : KeyValuesRepo<Key, Value>, AbstractExposedReadKeyValuesRepo<Key, Value>(
    database,
    tableName
) {
    /** Receives inserted pairs, including duplicate occurrences. */
    protected val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Publishes one event per inserted occurrence, without replay. */
    override val onNewValue: Flow<Pair<Key, Value>>
        get() = _onNewValue.asSharedFlow()
    /** Receives individual removals, preserving repeated key-value pairs. */
    protected val _onValueRemoved: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Reports rows deleted by [remove] and occurrences lost when [set] replaces a list. */
    override val onValueRemoved: Flow<Pair<Key, Value>>
        get() = _onValueRemoved.asSharedFlow()
    /** Receives a key when its whole list is cleared. */
    protected val _onDataCleared: MutableSharedFlow<Key> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Reports whole-key clears. Replacements use [onValueRemoved] and [onNewValue] instead. */
    override val onDataCleared: Flow<Key>
        get() = _onDataCleared.asSharedFlow()

    /** Assigns the columns for one occurrence of [v] under [k] in a single or batch insert statement. */
    protected abstract fun insert(k: Key, v: Value, it: UpdateBuilder<Int>)

    /**
     * Inserts one row per occurrence in list order within a transaction. Reports each successful insert
     * through [onNewValue] after the transaction returns.
     */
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

    /**
     * Reads and deletes the old rows for [toSet], then inserts all replacement rows in the same transaction.
     * An empty list removes the key. Afterward, compares pair counts to emit only excess old occurrences
     * through [onValueRemoved], followed by every inserted occurrence through [onNewValue].
     */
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

    /** Deletes every row for each supplied pair and emits it once per affected row. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        transaction(database) {
            toRemove.flatMap { (k, values) ->
                values.flatMap { v ->
                    val deleted = deleteWhere { selectById(k).and(selectByValue(v)) }
                    List(size = deleted) {
                        k to v
                    }
                }
            }
        }.forEach {
            _onValueRemoved.emit(it)
        }
    }

    /** Deletes all rows for [k] and emits [onDataCleared] even if the key had no rows. */
    override suspend fun clear(k: Key) {
        transaction(database) {
            deleteWhere { selectById(k) }
        }.also { _onDataCleared.emit(k) }
    }

    /** Read the same page after each batch because clearing whole lists shifts later matches forward. */
    override suspend fun clearWithValue(v: Value) {
        doAllWithCurrentPaging { page ->
            keys(
                v = v,
                pagination = page,
            ).also { matches ->
                matches.results.forEach { key ->
                    clear(k = key)
                }
            }
        }
    }
}
