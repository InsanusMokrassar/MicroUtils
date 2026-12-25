package dev.inmo.micro_utils.repos.transforms.kvs

import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.batchedNotifications
import dev.inmo.micro_utils.coroutines.lockerStripe
import dev.inmo.micro_utils.coroutines.withBatchWrite
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map

/**
 * Replaces lists in full. Additions and removals read the stored iterable from [original]
 * and write back the changed collection. Mutations through this adapter lock one stripe
 * or the whole adapter for a scan or batch. Reads and direct calls to [original] rely
 * on the underlying store and can observe intermediate steps of a replacement.
 * Conversion callbacks must not reenter a write on the same adapter.
 *
 * @param original Repository holding one collection per key.
 * @param listToValuesIterable Converts a list of distinct values for storage. Preserve its elements
 * and order so previously stored values remain an unchanged prefix of each append.
 */
open class KeyValuesFromKeyValueRepo<Key, Value, ValuesIterable : Iterable<Value>>(
    private val original: KeyValueRepo<Key, ValuesIterable>,
    private val listToValuesIterable: suspend (List<Value>) -> ValuesIterable
) : KeyValuesRepo<Key, Value>, ReadKeyValuesFromKeyValueRepo<Key, Value, ValuesIterable>(original) {
    /** Coordinates read-modify-write operations independently of the original repository's lock. */
    private val writes = SmartKeyRWLocker<Int>()

    /** Publishes stored elements from additions and replacements without replay. */
    private val _onNewValue = MutableSharedFlow<Pair<Key, Value>>(extraBufferCapacity = Int.MAX_VALUE)
    /** Publishes individual removals from this adapter without replay. */
    private val _onValueRemoved = MutableSharedFlow<Pair<Key, Value>>(extraBufferCapacity = Int.MAX_VALUE)
    /** Reports each element appended or assigned through this adapter after conversion and storage. */
    override val onNewValue: Flow<Pair<Key, Value>> = _onNewValue.asSharedFlow()
    /** Reports matching occurrences found by [remove], including removals requested by [removeWithValue]. */
    override val onValueRemoved: Flow<Pair<Key, Value>> = _onValueRemoved.asSharedFlow()
    /**
     * Forward every deletion from [original], including external ones. Drain the source while
     * a collector waits to write through this adapter. Each collector buffers pending events
     * without a size limit until it catches up or is cancelled.
     */
    override val onDataCleared: Flow<Key> = batchedNotifications(original.onValueRemoved)

    /**
     * Each backing KV event describes one completed assignment, including external writes.
     * Keep deletions on [onDataCleared] because independent flows have no common ordering.
     */
    override val onListAssigned = original.onNewValue.map { (key, values) ->
        key to values.distinct()
    }

    /**
     * Collects matching keys before deleting any entries so that pagination stays stable.
     * Unsets those keys in one batch, discarding their entire collections.
     */
    override suspend fun clearWithValue(v: Value) = writes.withWriteLock {
        val keys = mutableSetOf<Key>()

        doForAllWithNextPaging {
            original.keys(pagination = it).also {
                it.results.forEach {
                    if (contains(
                        k = it,
                        v = v
                    )) {
                        keys.add(it)
                    }
                }
            }
        }

        original.unset(toUnset = keys.toList())
    }

    /** Deletes the backing entry at [k]. Its removal event reaches [onDataCleared]. */
    override suspend fun clear(k: Key) = writes.withWriteLock(key = k.lockerStripe()) {
        original.unset(toUnset = listOf(element = k))
    }

    /**
     * Partitions each stored iterable into matches and survivors. Unsets empty entries
     * during the scan, writes the surviving lists in a batch and then reports each match.
     * A missing value produces no removal event.
     */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        writes.withBatchWrite(keys = toRemove.keys) {
            removeLocked(toRemove = toRemove)
        }.forEach {
            _onValueRemoved.emit(value = it)
        }
    }

    /** Mutates storage under the caller's write lock and defers event delivery until release. */
    private suspend fun removeLocked(toRemove: Map<Key, List<Value>>): List<Pair<Key, Value>> {
        val removed = mutableListOf<Pair<Key, Value>>()
        original.set(
            toSet = toRemove.mapNotNull { (k, removing) ->
                val exists = original.get(k = k) ?: return@mapNotNull null
                val (matching, remaining) = exists.distinct().partition {
                    it in removing
                }
                if (matching.isEmpty()) return@mapNotNull null
                matching.mapTo(destination = removed) {
                    k to it
                }
                if (remaining.isEmpty()) {
                    original.unset(toUnset = listOf(element = k))
                    return@mapNotNull null
                }
                k to listToValuesIterable(remaining)
            }.toMap()
        )
        return removed
    }

    /** Holds the global write lock across discovery and removal, then publishes occurrences. */
    override suspend fun removeWithValue(v: Value) {
        writes.withWriteLock {
            val toRemove = mutableMapOf<Key, List<Value>>()
            doForAllWithNextPaging {
                original.keys(pagination = it).also { page ->
                    page.results.forEach { key ->
                        val data = original.get(k = key) ?: return@forEach
                        if (v in data) {
                            toRemove[key] = listOf(element = v)
                        }
                    }
                }
            }
            removeLocked(toRemove = toRemove)
        }.forEach {
            _onValueRemoved.emit(value = it)
        }
    }

    /**
     * Snapshots [toSet] and converts every nonempty list before changing storage. Writes
     * complete lists without reading old values, then deletes keys with empty replacements.
     * Both calls share a write lock. A failed deletion leaves completed assignments intact.
     * After unlocking, reports each distinct assigned value through [onNewValue] in stored order.
     */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        if (toSet.isEmpty()) return

        var assigned = emptyMap<Key, ValuesIterable>()
        try {
            writes.withBatchWrite(keys = toSet.keys) {
                val snapshots = toSet.mapValues {
                    it.value.distinct()
                }
                val replacements = mutableMapOf<Key, ValuesIterable>()
                val removals = mutableListOf<Key>()
                snapshots.forEach { (key, values) ->
                    if (values.isEmpty()) {
                        removals.add(element = key)
                    } else {
                        replacements[key] = listToValuesIterable(values)
                    }
                }

                if (replacements.isNotEmpty()) {
                    original.set(toSet = replacements)
                    assigned = replacements
                }
                if (removals.isNotEmpty()) {
                    original.unset(toUnset = removals)
                }
            }
        } finally {
            assigned.forEach { (key, values) ->
                values.forEach { value ->
                    _onNewValue.emit(value = key to value)
                }
            }
        }
    }

    /**
     * Appends missing values in input order and skips keys with no additions. Only
     * the new suffix is published after the complete list is stored.
     */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        writes.withBatchWrite(keys = toAdd.keys) {
            addLocked(toAdd = toAdd)
        }.forEach {
            _onNewValue.emit(value = it)
        }
    }

    /** Builds and persists the new lists under the caller's write lock. */
    private suspend fun addLocked(toAdd: Map<Key, List<Value>>): List<Pair<Key, Value>> {
        val added = mutableListOf<Pair<Key, Value>>()
        val replacements = mutableMapOf<Key, ValuesIterable>()
        for ((key, values) in toAdd) {
            if (values.isEmpty()) continue
            val merged = original.get(k = key)?.toMutableSet() ?: mutableSetOf()
            val previousSize = merged.size
            if (!merged.addAll(elements = values)) continue
            val stored = listToValuesIterable(merged.toList())
            replacements[key] = stored
            stored.drop(n = previousSize).mapTo(destination = added) {
                key to it
            }
        }
        if (replacements.isNotEmpty()) original.set(toSet = replacements)
        return added
    }
}
