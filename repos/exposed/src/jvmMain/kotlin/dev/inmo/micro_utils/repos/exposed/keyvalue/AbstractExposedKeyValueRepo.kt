package dev.inmo.micro_utils.repos.exposed.keyvalue

import dev.inmo.micro_utils.repos.KeyValueRepo
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.update
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteAll
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * Stores a single value per key using subclass-defined column mappings. The same [update] hook fills
 * the value columns on existing rows and on inserts. Each batch runs in a transaction and publishes
 * its events after that transaction returns.
 *
 * @param database Database used for all reads and writes.
 * @param tableName SQL table name, derived by Exposed when omitted.
 * @param flowsExtraBufferCapacity Extra events each change flow can buffer for slow collectors.
 * @param flowsBufferOverflow Policy applied when a change flow's buffer fills up.
 */
abstract class AbstractExposedKeyValueRepo<Key, Value>(
    /** Shares the read delegate's database for insert, update and delete transactions. */
    override val database: Database,
    tableName: String? = null,
    flowsExtraBufferCapacity: Int = Int.MAX_VALUE,
    flowsBufferOverflow: BufferOverflow = BufferOverflow.SUSPEND
) : KeyValueRepo<Key, Value>, AbstractExposedReadKeyValueRepo<Key, Value>(
    database,
    tableName
) {
    /** Receives the key and input value for each write reported by [set]. */
    protected val _onNewValue = MutableSharedFlow<Pair<Key, Value>>(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)
    /** Receives keys collected by deletion transactions. */
    protected val _onValueRemoved = MutableSharedFlow<Key>(extraBufferCapacity = flowsExtraBufferCapacity, onBufferOverflow = flowsBufferOverflow)

    /** Publishes successful updates and inserts with a returned key, without replay. */
    override val onNewValue: Flow<Pair<Key, Value>> = _onNewValue.asSharedFlow()
    /** Publishes keys removed through this repository, without replay. */
    override val onValueRemoved: Flow<Key> = _onValueRemoved.asSharedFlow()

    /** Writes the columns representing [v] for [k] to [it] on both insert and update. */
    protected abstract fun update(k: Key, v: Value, it: UpdateBuilder<Int>)
    /** Assigns the key columns of a new row before [update] writes its value. */
    protected abstract fun insertKey(k: Key, v: Value, it: UpdateBuilder<Int>)

    /** Fills a new row by calling [insertKey] and then [update] on the same statement. */
    protected open fun insert(k: Key, v: Value, it: UpdateBuilder<Int>) {
        insertKey(k, v, it)
        update(k, v, it)
    }

    /**
     * Updates the value for each key and inserts a new row if no row was updated. After the transaction,
     * emits each updated pair and each inserted pair whose statement returned a non-null key.
     */
    override suspend fun set(toSet: Map<Key, Value>) {
        transaction(database) {
            toSet.mapNotNull { (k, v) ->
                if (update({ selectById(k) }) { update(k, v, it as UpdateBuilder<Int>) } > 0) {
                    k to v
                } else {
                    val inserted = insert {
                        insert(k, v, it)
                    }.getOrNull(keyColumn) != null
                    if (inserted) {
                        k to v
                    } else {
                        null
                    }
                }
            }
        }.forEach {
            _onNewValue.emit(it)
        }
    }

    /** Deletes rows for each requested key and reports the key only when the delete affected a row. */
    override suspend fun unset(toUnset: List<Key>) {
        transaction(database) {
            toUnset.mapNotNull { item ->
                if (deleteWhere { selectById(item) } > 0) {
                    item
                } else {
                    null
                }
            }
        }.forEach {
            _onValueRemoved.emit(it)
        }
    }

    /** Finds keys with [selectByValue], deletes rows via [selectByIds] and emits each distinct key once. */
    override suspend fun unsetWithValues(toUnset: List<Value>) {
        transaction(database) {
            toUnset.flatMap {
                val keys = selectAll().where { selectByValue(it) }.mapNotNull { it.asKey }
                deleteWhere { selectByIds(keys) }
                keys
            }
        }.distinct().forEach {
            _onValueRemoved.emit(it)
        }
    }

    /** Reads the keys before deleting all rows in the same transaction, then emits the captured keys. */
    override suspend fun clear() {
        transaction(database) {
            val keys = selectAll().map { it.asKey }

            deleteAll()

            keys
        }.also {
            it.forEach {
                _onValueRemoved.emit(it)
            }
        }
    }
}
