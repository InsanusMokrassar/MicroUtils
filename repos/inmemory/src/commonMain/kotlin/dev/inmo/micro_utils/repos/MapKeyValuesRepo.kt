package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.paginate
import kotlinx.coroutines.flow.*

/**
 * Reads one ordered list per key. Each query holds a read permit while it selects keys or
 * copies values, preserving repeated occurrences.
 *
 * @param map Live lists indexed by key. The map's iteration order determines key order.
 * @param locker Lock to share with writers that change the map or its lists.
 */
class MapReadKeyValuesRepo<Key, Value>(
    private val map: Map<Key, List<Value>> = emptyMap(),
    private val locker: SmartRWLocker = SmartRWLocker()
) : ReadKeyValuesRepo<Key, Value> {
    /** Pages the list for [k] from either end. A missing key yields an empty page with the requested page and size. */
    override suspend fun get(k: Key, pagination: Pagination, reversed: Boolean): PaginationResult<Value> {
        return locker.withReadAcquire {
            map[k].orEmpty().paginate(pagination, reversed)
        }
    }

    /** Copies the list for [k] in the requested direction, returning an empty list for a missing key. */
    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> {
        return locker.withReadAcquire {
            val values = map[k] ?: return@withReadAcquire emptyList()
            if (reversed) values.reversed() else values.toList()
        }
    }

    /** Copies the map and each list under one read permit. [reverseLists] affects only the order within lists. */
    override suspend fun getAll(reverseLists: Boolean): Map<Key, List<Value>> {
        return locker.withReadAcquire {
            if (reverseLists) {
                map.mapValues { it.value.reversed() }
            } else {
                map.mapValues {
                    it.value.toList()
                }
            }
        }
    }

    /** Pages the map's key sequence, reversing the entire sequence first when [reversed] is true. */
    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<Key> {
        return locker.withReadAcquire {
            map.keys.toList().paginate(pagination, reversed)
        }
    }

    /** Filters keys before paging. Each key contributes once even if its list contains several copies of [v]. */
    override suspend fun keys(v: Value, pagination: Pagination, reversed: Boolean): PaginationResult<Key> {
        return locker.withReadAcquire {
            map.keys.filter { map[it] ?.contains(v) == true }.paginate(pagination, reversed)
        }
    }

    /** Checks map membership, including keys supplied with empty lists. */
    override suspend fun contains(k: Key): Boolean = locker.withReadAcquire { map.containsKey(k) }

    /** Searches only the list for [k], returning false for a missing key. */
    override suspend fun contains(k: Key, v: Value): Boolean = locker.withReadAcquire { map[k] ?.contains(v) } == true

    /** Returns the list length including duplicates, or zero for a missing key. */
    override suspend fun count(k: Key): Long = locker.withReadAcquire { map[k] ?.size } ?.toLong() ?: 0L

    /** Sums all list lengths so repeated values count once per occurrence. */
    override suspend fun count(): Long = locker.withReadAcquire {
        map.values.sumOf { it.size.toLong() }
    }
}

/**
 * Appends to or replaces per-key lists under a write lock. Whole-list snapshots follow
 * write order. Individual occurrence events are published after unlocking and can interleave.
 *
 * @param map Mutable storage with a separate list for each key.
 * @param locker Lock to share with any reader or writer of the map or its lists.
 */
class MapWriteKeyValuesRepo<Key, Value>(
    private val map: MutableMap<Key, MutableList<Value>> = mutableMapOf(),
    private val locker: SmartRWLocker = SmartRWLocker()
) : WriteKeyValuesRepo<Key, Value> {
    /** Buffers additions and replacement values for active subscribers. */
    private val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MapsReposDefaultMutableSharedFlow()
    /** Publishes each supplied occurrence in list order, including duplicates. */
    override val onNewValue: Flow<Pair<Key, Value>> by lazy {
        _onNewValue.asSharedFlow()
    }
    /** Receives the entries captured by [removeValues] before their lists changed. */
    private val _onValueRemoved: MutableSharedFlow<Pair<Key, Value>> = MapsReposDefaultMutableSharedFlow()
    /** Publishes each occurrence removed by [remove], [removeWithValue] or [clearWithValue]. */
    override val onValueRemoved: Flow<Pair<Key, Value>> by lazy {
        _onValueRemoved.asSharedFlow()
    }
    /** Buffers keys dropped from the map by explicit clears and removals. */
    private val _onDataCleared: MutableSharedFlow<Key> = MapsReposDefaultMutableSharedFlow()
    /** Publishes a key when its list is removed, including replacement with an empty list. */
    override val onDataCleared: Flow<Key> by lazy {
        _onDataCleared.asSharedFlow()
    }

    /** Non-suspending publication keeps the snapshot in the same order as map mutations. */
    private val changes = MapsReposDefaultMutableSharedFlow<Map<Key, List<Value>?>>()

    /** Report a detached list or a deletion for each affected key, including equal assignments. */
    override val onListsChanged = changes.asSharedFlow()

    /** Track completed changes even if a subsequent key fails. Copy lists only for active subscribers. */
    private suspend inline fun <R> changeLists(action: (MutableSet<Key>) -> R): R = locker.withWriteLock {
        val changed = mutableSetOf<Key>()
        try {
            action(changed)
        } finally {
            if (changed.isNotEmpty() && changes.subscriptionCount.value > 0) {
                changes.tryEmit(
                    value = changed.associateWith {
                        map[it]?.toList()
                    }
                )
            }
        }
    }

    /** Appends all occurrences in order. An empty input list leaves its key untouched. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        changeLists { changed ->
            toAdd.forEach { (k, vs) ->
                if (vs.isEmpty()) return@forEach
                map.getOrPut(k) { mutableListOf() }.addAll(vs)
                changed.add(element = k)
            }
        }
        toAdd.forEach { (k, vs) ->
            vs.forEach { v ->
                _onNewValue.emit(k to v)
            }
        }
    }

    /**
     * Replaces each list with a mutable copy or drops its key for an empty list. Emits cleared keys
     * first and all supplied values next. Displaced values produce no individual removal events.
     */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        if (toSet.isEmpty()) return

        val cleared = mutableListOf<Key>()
        changeLists { changed ->
            toSet.forEach { (key, values) ->
                if (values.isEmpty()) {
                    if (map.remove(key = key) == null) return@forEach
                    cleared.add(element = key)
                } else {
                    map[key] = values.toMutableList()
                }
                changed.add(element = key)
            }
        }
        cleared.forEach {
            _onDataCleared.emit(value = it)
        }
        toSet.forEach { (k, v) ->
            v.forEach {
                _onNewValue.emit(k to it)
            }
        }
    }

    /** Removes every occurrence of the specified values from each selected key, dropping empty lists. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        if (toRemove.isEmpty()) return
        removeValues { toRemove }
    }

    /**
     * Computes matches under the write lock, recording every matching occurrence before modifying
     * the lists. Publishes removed pairs before the keys whose lists are now empty.
     */
    private suspend fun removeValues(valuesToRemove: () -> Map<Key, List<Value>>) {
        val removed = mutableListOf<Pair<Key, Value>>()
        val cleared = mutableListOf<Key>()
        changeLists { changed ->
            valuesToRemove().forEach { (key, values) ->
                val stored = map[key] ?: return@forEach
                val matches = values.toSet()
                stored.filter {
                    it in matches
                }.mapTo(destination = removed) {
                    key to it
                }
                val modified = stored.removeAll(matches)
                if (stored.isEmpty()) {
                    map.remove(key)
                    cleared.add(key)
                }
                if (modified || stored.isEmpty()) changed.add(element = key)
            }
        }
        removed.forEach {
            _onValueRemoved.emit(it)
        }
        cleared.forEach {
            _onDataCleared.emit(it)
        }
    }

    /** Removes every occurrence of [v] across the map and preserves the order of remaining values. */
    override suspend fun removeWithValue(v: Value) {
        removeValues {
            map.filterValues {
                v in it
            }.mapValues {
                listOf(element = v)
            }
        }
    }

    /** Drops the whole list for [k] and emits only [onDataCleared] when the key existed. */
    override suspend fun clear(k: Key) {
        val cleared = changeLists { changed ->
            map.remove(key = k) != null && changed.add(element = k)
        }
        if (cleared) _onDataCleared.emit(value = k)
    }

    /** Empties every list containing [v], reporting all its pairs and then the removed key. */
    override suspend fun clearWithValue(v: Value) {
        removeValues {
            map.filterValues {
                v in it
            }
        }
    }
}

/**
 * Combines [MapReadKeyValuesRepo] and [MapWriteKeyValuesRepo] over the same mutable lists.
 *
 * @param map Live storage with a separate ordered list for each key.
 * @param locker Coordinates both delegates. Changes outside the delegates bypass their notifications.
 */
@Suppress("DELEGATED_MEMBER_HIDES_SUPERTYPE_OVERRIDE")
class MapKeyValuesRepo<Key, Value>(
    private val map: MutableMap<Key, MutableList<Value>> = mutableMapOf(),
    private val locker: SmartRWLocker = SmartRWLocker()
) : KeyValuesRepo<Key, Value>,
    ReadKeyValuesRepo<Key, Value> by MapReadKeyValuesRepo(map, locker),
    WriteKeyValuesRepo<Key, Value> by MapWriteKeyValuesRepo(map, locker)

/**
 * Creates a [MapKeyValuesRepo] with its own mutable copies of this map and its lists.
 * Subsequent structural changes are independent. Both maps still refer to the same value objects.
 */
fun <K, V> MutableMap<K, List<V>>.asKeyValuesRepo(locker: SmartRWLocker = SmartRWLocker()): KeyValuesRepo<K, V> = MapKeyValuesRepo(
    map { (k, v) -> k to v.toMutableList() }.toMap().toMutableMap(),
    locker
)
