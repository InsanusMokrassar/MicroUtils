package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.paginate
import kotlinx.coroutines.flow.*

/**
 * [Map]-based [ReadKeyValuesRepo]. All internal operations will be locked with [locker] (mostly with
 * [SmartRWLocker.withReadAcquire])
 *
 * **Warning**: It is not recommended to use constructor with both [Map] and [SmartRWLocker]. Besides, in case
 * you are using your own [Map] as a [map] you should be careful with operations on this [map]
 */
class MapReadKeyValuesRepo<Key, Value>(
    private val map: Map<Key, List<Value>> = emptyMap(),
    private val locker: SmartRWLocker = SmartRWLocker()
) : ReadKeyValuesRepo<Key, Value> {
    /** Slice values in the requested direction and retain the pagination for absent keys. */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> {
        return locker.withReadAcquire {
            map[k].orEmpty().paginate(
                with = pagination,
                reversed = reversed
            )
        }
    }

    /** Copy the list while holding the lock so later writes cannot change the result. */
    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> {
        return locker.withReadAcquire {
            val values = map[k] ?: return@withReadAcquire emptyList()
            if (reversed) values.reversed() else values.toList()
        }
    }

    /** Snapshot every list, including lists read in the original order. */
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

    /** Apply the page offset after choosing the iteration direction. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> {
        return locker.withReadAcquire {
            map.keys.toList().paginate(
                with = pagination,
                reversed = reversed
            )
        }
    }

    /** Filter by [v] before applying direction and offset to the selected keys. */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> {
        return locker.withReadAcquire {
            map.keys.filter {
                map[it]?.contains(v) == true
            }.paginate(
                with = pagination,
                reversed = reversed
            )
        }
    }

    override suspend fun contains(k: Key): Boolean = locker.withReadAcquire { map.containsKey(k) }

    override suspend fun contains(k: Key, v: Value): Boolean = locker.withReadAcquire { map[k] ?.contains(v) } == true

    override suspend fun count(k: Key): Long = locker.withReadAcquire { map[k] ?.size } ?.toLong() ?: 0L

    override suspend fun count(): Long = locker.withReadAcquire {
        map.values.sumOf { it.size.toLong() }
    }
}

/**
 * [MutableMap]-based [WriteKeyValuesRepo]. All internal operations will be locked with [locker] (mostly with
 * [SmartRWLocker.withWriteLock])
 *
 * **Warning**: It is not recommended to use constructor with both [MutableMap] and [SmartRWLocker]. Besides, in case
 * you are using your own [MutableMap] as a [map] you should be careful with operations on this [map]
 */
class MapWriteKeyValuesRepo<Key, Value>(
    private val map: MutableMap<Key, MutableList<Value>> = mutableMapOf(),
    private val locker: SmartRWLocker = SmartRWLocker()
) : WriteKeyValuesRepo<Key, Value> {
    private val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MapsReposDefaultMutableSharedFlow()
    override val onNewValue: Flow<Pair<Key, Value>> by lazy {
        _onNewValue.asSharedFlow()
    }
    private val _onValueRemoved: MutableSharedFlow<Pair<Key, Value>> = MapsReposDefaultMutableSharedFlow()
    override val onValueRemoved: Flow<Pair<Key, Value>> by lazy {
        _onValueRemoved.asSharedFlow()
    }
    private val _onDataCleared: MutableSharedFlow<Key> = MapsReposDefaultMutableSharedFlow()
    override val onDataCleared: Flow<Key> by lazy {
        _onDataCleared.asSharedFlow()
    }

    /** Append each occurrence under the lock, then report the stored values in input order. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        locker.withWriteLock {
            toAdd.forEach { (key, values) ->
                if (values.isEmpty()) return@forEach
                map.getOrPut(key = key) {
                    mutableListOf()
                }.addAll(elements = values)
            }
        }
        toAdd.forEach { (key, values) ->
            values.forEach {
                _onNewValue.emit(value = key to it)
            }
        }
    }

    /** Preserve repeated values and notify subscribers when an empty replacement clears a key. */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        if (toSet.isEmpty()) return

        val cleared = mutableListOf<Key>()
        locker.withWriteLock {
            toSet.forEach { (key, values) ->
                if (values.isEmpty()) {
                    if (map.remove(key = key) != null) cleared.add(element = key)
                } else {
                    map[key] = values.toMutableList()
                }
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

    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        if (toRemove.isEmpty()) return
        removeValues { toRemove }
    }

    /** Report only stored pairs removed under the lock and notify listeners after unlocking. */
    private suspend fun removeValues(valuesToRemove: () -> Map<Key, List<Value>>) {
        val removed = mutableListOf<Pair<Key, Value>>()
        val cleared = mutableListOf<Key>()
        locker.withWriteLock {
            valuesToRemove().forEach { (key, values) ->
                val stored = map[key] ?: return@forEach
                val matches = values.toSet()
                stored.filter {
                    it in matches
                }.mapTo(destination = removed) {
                    key to it
                }
                stored.removeAll(elements = matches)
                if (stored.isEmpty()) {
                    map.remove(key)
                    cleared.add(key)
                }
            }
        }
        removed.forEach {
            _onValueRemoved.emit(it)
        }
        cleared.forEach {
            _onDataCleared.emit(it)
        }
    }

    /** Remove all matches, including repeated values, and clear the keys left empty. */
    override suspend fun removeWithValue(v: Value) {
        removeValues {
            map.filterValues {
                v in it
            }.mapValues {
                listOf(element = v)
            }
        }
    }

    override suspend fun clear(k: Key) {
        locker.withWriteLock {
            map.remove(k)
        } ?.also { _onDataCleared.emit(k) }
    }

    /** Clear the complete list of each key containing [v] in the same write operation. */
    override suspend fun clearWithValue(v: Value) {
        removeValues {
            map.filterValues {
                v in it
            }
        }
    }
}

/**
 * [MutableMap]-based [KeyValuesRepo]. All internal operations will be locked with [locker]
 *
 * **Warning**: It is not recommended to use constructor with both [MutableMap] and [SmartRWLocker]. Besides, in case
 * you are using your own [MutableMap] as a [map] you should be careful with operations on this [map]
 */
@Suppress("DELEGATED_MEMBER_HIDES_SUPERTYPE_OVERRIDE")
class MapKeyValuesRepo<Key, Value>(
    private val map: MutableMap<Key, MutableList<Value>> = mutableMapOf(),
    private val locker: SmartRWLocker = SmartRWLocker()
) : KeyValuesRepo<Key, Value>,
    ReadKeyValuesRepo<Key, Value> by MapReadKeyValuesRepo(map, locker),
    WriteKeyValuesRepo<Key, Value> by MapWriteKeyValuesRepo(map, locker)

/**
 * [MutableMap]-based [KeyValuesRepo]. All internal operations will be locked with [locker]
 *
 * **Warning**: In case you are using your own [MutableMap] as [this] receiver you should be careful with operations on [this] map
 */
fun <K, V> MutableMap<K, List<V>>.asKeyValuesRepo(locker: SmartRWLocker = SmartRWLocker()): KeyValuesRepo<K, V> = MapKeyValuesRepo(
    map { (k, v) -> k to v.toMutableList() }.toMap().toMutableMap(),
    locker
)
