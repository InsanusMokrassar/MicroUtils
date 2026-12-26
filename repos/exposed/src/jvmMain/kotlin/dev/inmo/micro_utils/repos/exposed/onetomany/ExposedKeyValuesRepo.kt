package dev.inmo.micro_utils.repos.exposed.onetomany

import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.exposed.ColumnAllocator
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select

/** Alternative name for the writable one-to-many [ExposedKeyValuesRepo]. */
typealias ExposedOneToManyKeyValueRepo1<Key, Value> = ExposedKeyValuesRepo<Key, Value>
/**
 * Stores each value once per key. The default [set] skips unchanged lists after removing repeats,
 * clears each changed key and then calls [add] for the nonempty replacements. These steps use separate
 * transactions, so an insertion failure can leave the affected keys cleared. This instance serializes
 * writes. Independent writers must coordinate through the database to avoid inserting the same pair.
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
    /** Capture actual rows inside their write transaction when a list subscriber is present. */
    private val changes = ExposedListChanges(source = this)

    /** Report one final list or deletion per affected key, including direct repository writes. */
    override val onListsChanged = changes.flow

    /** Receives each newly inserted pair once per operation. */
    protected val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Publishes one event per inserted pair, without replay. */
    override val onNewValue: Flow<Pair<Key, Value>>
        get() = _onNewValue
    /** Receives each removed key-value pair once. */
    protected val _onValueRemoved: MutableSharedFlow<Pair<Key, Value>> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Reports individually removed pairs and the matching pairs from [clearWithValue]. */
    override val onValueRemoved: Flow<Pair<Key, Value>>
        get() = _onValueRemoved
    /** Receives a key when its whole list is cleared. */
    protected val _onDataCleared: MutableSharedFlow<Key> = MutableSharedFlow(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Reports explicit clears, the clear step of [set] and keys that lose their final value. */
    override val onDataCleared: Flow<Key>
        get() = _onDataCleared

    /** Append unseen values in input order, publishing one snapshot per affected list. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) = changes.add(
        toAdd = toAdd,
        onNewValue = _onNewValue,
    ) { key, value, row ->
        row[keyColumn] = key
        row[valueColumn] = value
    }

    /** Publish each distinct list once, including equal assignments skipped by the default implementation. */
    override suspend fun set(toSet: Map<Key, List<Value>>) = changes.batch(assignments = toSet) {
        super<KeyValuesRepo>.set(toSet = toSet)
    }

    /** Reports each deleted pair and each key that loses its last value. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) = removePairs(
        toRemove = toRemove,
        changes = changes,
        onValueRemoved = _onValueRemoved,
        onDataCleared = _onDataCleared,
    ) {
        keyColumn inList it
    }

    /** Deletes only rows containing [v]. Reports each removed pair and each newly empty key once. */
    override suspend fun removeWithValue(v: Value) {
        changes.write(
            affected = { (removed, _) ->
                removed.map {
                    it.first
                }
            },
            statement = statement@{
                val matched = selectByValue(v)
                val rows = select(column = keyColumn).where(predicate = matched).map {
                    it.asKey to v
                }
                if (rows.isEmpty()) return@statement emptyList<Pair<Key, Value>>() to emptySet<Key>()

                val deleted = deleteWhere {
                    matched
                }
                removedRowsAndKeys(
                    rows = rows,
                    deletedCount = deleted,
                ) {
                    keyColumn inList it
                }
            }
        ) { (removed, cleared) ->
            removed.forEach {
                _onValueRemoved.emit(value = it)
            }
            cleared.forEach {
                _onDataCleared.emit(value = it)
            }
        }
    }

    /** Deletes all rows for [k] and emits [onDataCleared] even if the key had no rows. */
    override suspend fun clear(k: Key) = changes.clear(
        key = k,
        onDataCleared = _onDataCleared,
    )

    /**
     * Delete whole lists containing [v]. Compare affected rows to avoid reporting assignments
     * for keys retained by a trigger. Report [v] once per matching removal and keys left empty.
     */
    override suspend fun clearWithValue(v: Value) {
        changes.write(
            affected = { (removed, _) ->
                removed.map {
                    it.first
                }
            },
            statement = {
                val matches = select(column = keyColumn).where(predicate = selectByValue(v))
                val rows = selectAll().where {
                    keyColumn inSubQuery matches
                }.map {
                    it.asKey to it.asObject
                }
                val keys = rows.mapTo(destination = mutableSetOf()) {
                    it.first
                }
                val deleted = deleteWhere {
                    keyColumn inList keys
                }
                removedRowsAndKeys(
                    rows = rows,
                    deletedCount = deleted,
                ) {
                    keyColumn inList it
                }
            }
        ) { (removed, cleared) ->
            val byKey = removed.groupBy {
                it.first
            }
            for ((key, pairs) in byKey) {
                for (pair in pairs) {
                    if (pair.second == v) _onValueRemoved.emit(value = pair)
                }
                if (key in cleared) _onDataCleared.emit(value = key)
            }
        }
    }
}
