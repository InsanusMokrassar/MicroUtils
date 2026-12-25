package dev.inmo.micro_utils.repos.exposed.onetomany

import kotlinx.coroutines.flow.FlowCollector
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select

/** Bound the OR chains built by the default selectByIds predicate below SQLite's expression depth limit. */
internal const val keysPerQuery = 500

/**
 * Compares [rows] with the state after deletion and replacement in the current transaction.
 * A complete delete leaves only [inserted] occurrences to match against the old pairs. If a trigger
 * kept some rows, read their values as well as the keys in the same query.
 *
 * @return Lost occurrences and newly empty keys, both in first occurrence order.
 */
internal fun <Key, Value> AbstractExposedReadKeyValuesRepo<Key, Value>.removedRowsAndKeys(
    rows: List<Pair<Key, Value>>,
    deletedCount: Int = rows.size,
    inserted: List<Pair<Key, Value>> = emptyList(),
    selectKeys: (List<Key>) -> Op<Boolean> = selectByIds,
): Pair<List<Pair<Key, Value>>, Set<Key>> {
    if (deletedCount == 0) return emptyList<Pair<Key, Value>>() to emptySet<Key>()

    val cleared = rows.mapTo(destination = mutableSetOf()) {
        it.first
    }
    val batches = cleared.chunked(size = keysPerQuery)
    val remaining = if (deletedCount == rows.size) {
        batches.forEach { keys ->
            select(column = keyColumn).where(predicate = selectKeys(keys)).withDistinct().forEach {
                cleared.remove(element = it.asKey)
            }
        }
        inserted
    } else {
        batches.flatMap { keys ->
            select(columns = columns).where(predicate = selectKeys(keys)).map {
                val key = it.asKey
                cleared.remove(element = key)
                key to it.asObject
            }
        }
    }
    if (remaining.isEmpty()) return rows to cleared

    val counts = remaining.groupingBy {
        it
    }.eachCount().toMutableMap()
    val removed = rows.filter { pair ->
        val count = counts[pair] ?: 0
        if (count > 0) counts[pair] = count - 1
        count == 0
    }
    return removed to cleared
}

/**
 * Deletes all occurrences of each requested pair. After the transaction succeeds, publishes one pair
 * per affected row, followed by one clear per key that lost its last value.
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
                values.flatMap { value ->
                    val deleted = deleteWhere {
                        selectById(key) and selectByValue(value)
                    }
                    List(size = deleted) {
                        key to value
                    }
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
