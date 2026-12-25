package dev.inmo.micro_utils.repos.exposed.onetomany

import dev.inmo.micro_utils.pagination.utils.getAllWithNextPaging
import dev.inmo.micro_utils.repos.KeyValuesRepo
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere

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
    /** Capture actual rows inside their write transaction when a list subscriber is present. */
    private val changes = ExposedListChanges(source = this)

    /** Report one final list or deletion per affected key, including direct repository writes. */
    override val onListsChanged = changes.flow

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
    /** Reports explicit clears and keys left without rows by a removal or replacement. */
    override val onDataCleared: Flow<Key>
        get() = _onDataCleared.asSharedFlow()

    /** Assigns the columns for one occurrence of [v] under [k] in a single or batch insert statement. */
    protected abstract fun insert(k: Key, v: Value, it: UpdateBuilder<Int>)

    /** Publish one occurrence per successful insert and one snapshot per affected list. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) = changes.add(
        toAdd = toAdd,
        onNewValue = _onNewValue,
        insertRow = ::insert,
    )

    /**
     * Reads and deletes the old rows for [toSet], then inserts all replacement rows in the same transaction.
     * Reports excess old occurrences through [onValueRemoved], keys left empty through [onDataCleared]
     * and every inserted occurrence through [onNewValue]. A nonempty replacement keeps the key.
     */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        if (toSet.isEmpty()) return
        val prepreparedData = toSet.flatMap { (k, vs) ->
            vs.map { v ->
                k to v
            }
        }

        changes.write(
            affected = { (removed, inserted, _) ->
                (removed + inserted).map {
                    it.first
                }
            },
            statement = {
                val matched = selectByIds(toSet.keys.toList())
                val oldObjects = selectAll().where(predicate = matched).map {
                    it.asKey to it.asObject
                }

                val deleted = deleteWhere {
                    matched
                }
                val inserted = batchInsert(
                    data = prepreparedData,
                ) { (k, v) ->
                    insert(
                        k = k,
                        v = v,
                        it = this,
                    )
                }.map {
                    it.asKey to it.asObject
                }
                val (removed, cleared) = removedRowsAndKeys(
                    rows = oldObjects,
                    deletedCount = deleted,
                    inserted = inserted,
                )
                Triple(
                    first = removed,
                    second = inserted,
                    third = cleared,
                )
            }
        ) { (removed, insertedResults, cleared) ->
            removed.forEach {
                _onValueRemoved.emit(value = it)
            }
            cleared.forEach {
                _onDataCleared.emit(value = it)
            }
            insertedResults.forEach {
                _onNewValue.emit(value = it)
            }
        }
    }

    /** Reports each deleted occurrence and each key that loses its last value. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) = removePairs(
        toRemove = toRemove,
        changes = changes,
        onValueRemoved = _onValueRemoved,
        onDataCleared = _onDataCleared,
    )

    /** Deletes all rows for [k] and emits [onDataCleared] even if the key had no rows. */
    override suspend fun clear(k: Key) = changes.clear(
        key = k,
        onDataCleared = _onDataCleared,
    )

    /** Collect distinct matches before clearing so a trigger cannot make us retry a retained key forever. */
    override suspend fun clearWithValue(v: Value) = changes.batch {
        val matches = getAllWithNextPaging { page ->
            keys(
                v = v,
                pagination = page,
            )
        }
        matches.forEach {
            clear(k = it)
        }
    }
}
