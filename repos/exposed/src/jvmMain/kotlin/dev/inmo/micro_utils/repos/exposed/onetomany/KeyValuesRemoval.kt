package dev.inmo.micro_utils.repos.exposed.onetomany

import kotlinx.coroutines.flow.FlowCollector
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select

/** Bound the OR chains built by the default selectByIds predicate below SQLite's expression depth limit. */
internal const val keysPerQuery = 500

/**
 * Compares [rows] with the state after deletion and replacement in the current transaction. When
 * [deletedCount] confirms a complete delete, only [inserted] can retain an old pair. Otherwise
 * check the remaining rows, including any copies retained by triggers.
 *
 * @return Lost pairs and newly empty keys, each once in first occurrence order.
 */
internal fun <Key, Value> AbstractExposedReadKeyValuesRepo<Key, Value>.removedRowsAndKeys(
    rows: List<Pair<Key, Value>>,
    deletedCount: Int? = null,
    inserted: List<Pair<Key, Value>> = emptyList(),
    selectKeys: (List<Key>) -> Op<Boolean> = selectByIds,
): Pair<List<Pair<Key, Value>>, Set<Key>> {
    if (rows.isEmpty() || deletedCount == 0) return emptyList<Pair<Key, Value>>() to emptySet<Key>()

    val removed = rows.toMutableSet()
    val cleared = removed.mapTo(destination = mutableSetOf()) {
        it.first
    }
    val batches = cleared.chunked(size = keysPerQuery)
    if (deletedCount == rows.size) {
        batches.forEach { keys ->
            select(column = keyColumn).where(predicate = selectKeys(keys)).withDistinct().forEach {
                cleared.remove(element = it.asKey)
            }
        }
        inserted.forEach {
            removed.remove(element = it)
        }
    } else {
        batches.forEach { keys ->
            select(columns = columns).where(predicate = selectKeys(keys)).forEach {
                val key = it.asKey
                cleared.remove(element = key)
                removed.remove(element = key to it.asObject)
            }
        }
    }
    return removed.toList() to cleared
}

/**
 * Deletes all stored copies of each requested pair. After the transaction succeeds, publishes each
 * removed pair once, followed by one clear per key that lost its last value.
 */
internal suspend fun <Key, Value> AbstractExposedReadKeyValuesRepo<Key, Value>.removePairs(
    toRemove: Map<Key, List<Value>>,
    changes: ExposedListChanges<Key, Value>,
    onValueRemoved: FlowCollector<Pair<Key, Value>>,
    onDataCleared: FlowCollector<Key>,
    selectKeys: (List<Key>) -> Op<Boolean> = selectByIds,
) {
    if (toRemove.isEmpty()) return

    changes.write(
        affected = { (removed, _) ->
            removed.map {
                it.first
            }
        },
        statement = {
            val rows = toRemove.flatMap { (key, values) ->
                values.distinct().mapNotNull { value ->
                    val deleted = deleteWhere {
                        selectById(key) and selectByValue(value)
                    }
                    if (deleted > 0) key to value else null
                }
            }
            removedRowsAndKeys(
                rows = rows,
                selectKeys = selectKeys,
            )
        }
    ) { (removed, cleared) ->
        removed.forEach {
            onValueRemoved.emit(value = it)
        }
        cleared.forEach {
            onDataCleared.emit(value = it)
        }
    }
}
