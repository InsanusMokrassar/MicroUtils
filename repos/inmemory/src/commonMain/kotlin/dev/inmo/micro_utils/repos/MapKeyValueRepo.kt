package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.changeResults
import dev.inmo.micro_utils.pagination.utils.paginate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Each page reads a snapshot of the entries under a read permit without changing access order.
 * Key and value pages share the natural order of keys when all keys have the same comparable
 * runtime type. Otherwise both follow map iteration order, which a direct [get] can change.
 *
 * @param map Live source of keys and values.
 * @param locker Lock to share with writers that update [map].
 */
class ReadMapKeyValueRepo<Key, Value>(
    /** Live source of the key-value pairs copied for each page. */
    protected val map: Map<Key, Value>,
    private val locker: SmartRWLocker
) : ReadKeyValueRepo<Key, Value> {
    /**
     * Creates a reader with its own lock.
     *
     * @param map Entries to read, assumed stable while the reader accesses them.
     */
    constructor(map: Map<Key, Value> = emptyMap()) : this(map, SmartRWLocker())

    /** Looks up [k] directly. Use [contains] to distinguish a stored null from a missing key. */
    override suspend fun get(k: Key): Value? = locker.withReadAcquire {
        map[k]
    }

    /** Copies pairs in map order and sorts them by key only for homogeneous comparable keys. */
    @Suppress("UNCHECKED_CAST")
    private fun orderedEntries(): List<Pair<Key, Value>> {
        val entries = map.toList()
        val first = entries.firstOrNull()?.first as? Comparable<*> ?: return entries
        for ((key, _) in entries) {
            if (key == null || key::class != first::class) return entries
        }

        return entries.sortedBy {
            it.first as Comparable<Any>
        }
    }

    /** Selects one component per paged pair, retaining nulls and the total before pagination. */
    private inline fun <T> List<Pair<Key, Value>>.page(
        pagination: Pagination,
        reversed: Boolean,
        select: (Pair<Key, Value>) -> T
    ): PaginationResult<T> = paginate(
        with = pagination,
        reversed = reversed
    ).changeResults {
        results.map(transform = select)
    }

    /** Returns the values in key order without looking up the selected keys in the live map. */
    override suspend fun values(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> = locker.withReadAcquire {
        orderedEntries().page(
            pagination = pagination,
            reversed = reversed
        ) {
            it.second
        }
    }

    /** Applies [reversed] to the complete ordered snapshot before selecting [pagination]. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = locker.withReadAcquire {
        orderedEntries().page(
            pagination = pagination,
            reversed = reversed
        ) {
            it.first
        }
    }

    /** Filters the snapshot by [v], including stored nulls, before computing the page and its total. */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = locker.withReadAcquire {
        orderedEntries().filter {
            it.second == v
        }.page(
            pagination = pagination,
            reversed = reversed
        ) {
            it.first
        }
    }

    /** Copies the map in its iteration order, without sorting keys or copying individual values. */
    override suspend fun getAll(): Map<Key, Value> = locker.withReadAcquire { map.toMap() }

    /** Checks key membership independently of the stored value. */
    override suspend fun contains(key: Key): Boolean = locker.withReadAcquire { map.containsKey(key) }

    /** Reads the map size, counting every key once even when multiple keys share a value. */
    override suspend fun count(): Long = locker.withReadAcquire { map.size.toLong() }
}

/**
 * Mutates the backing map under a write lock. Each writer has its own change streams, so
 * another writer holding the same lock can change the map without publishing to these streams.
 *
 * @param map Storage updated in place.
 * @param locker Lock to share with other readers and writers of [map].
 */
class WriteMapKeyValueRepo<Key, Value>(
    private val map: MutableMap<Key, Value>,
    private val locker: SmartRWLocker
) : WriteKeyValueRepo<Key, Value> {
    /** Buffers [set] entries for active subscribers. */
    private val _onNewValue: MutableSharedFlow<Pair<Key, Value>> = MapsReposDefaultMutableSharedFlow()
    /** Publishes each assigned pair, including replacements equal to the old value. */
    override val onNewValue: Flow<Pair<Key, Value>> by lazy {
        _onNewValue.asSharedFlow()
    }
    /** Collects removal notifications from both deletion paths. */
    private val _onValueRemoved: MutableSharedFlow<Key> = MapsReposDefaultMutableSharedFlow()
    /** Publishes the keys removed by [unset] and [unsetWithValues] without replay. */
    override val onValueRemoved: Flow<Key> by lazy {
        _onValueRemoved.asSharedFlow()
    }
    /**
     * Creates a writer with its own lock.
     *
     * @param map Mutable storage for exclusive use by this writer.
     */
    constructor(map: MutableMap<Key, Value> = mutableMapOf()) : this(map, SmartRWLocker())

    /**
     * Assigns each value under one write lock and publishes the batch after unlocking.
     * Some platforms skip equal values in `putAll`, losing changes to a set's iteration order.
     */
    override suspend fun set(toSet: Map<Key, Value>) {
        if (toSet.isEmpty()) return
        locker.withWriteLock {
            for ((key, value) in toSet) {
                map[key] = value
            }
        }
        toSet.forEach { (k, v) -> _onNewValue.emit(k to v) }
    }

    /** Checks membership before and after removal so even a stored null produces one event per removed key. */
    override suspend fun unset(toUnset: List<Key>) {
        if (toUnset.isEmpty()) return
        locker.withWriteLock {
            val valuesToNotify = mutableSetOf<Key>()
            toUnset.forEach { k ->
                val exists = map.containsKey(k)
                if (exists) {
                    val valueByKey = map.remove(k)
                    if ((map.containsKey(k) == false)) {
                        valuesToNotify.add(k)
                    }
                }
            }
            valuesToNotify
        }.forEach { _onValueRemoved.emit(it) }
    }

    /** Collects non-null keys with values in [toUnset], then removes and emits each key under the write lock. */
    override suspend fun unsetWithValues(toUnset: List<Value>) {
        locker.withWriteLock {
            map.mapNotNull { (k, v) ->
                k.takeIf { v in toUnset }
            }.forEach {
                map.remove(it)
                _onValueRemoved.emit(it)
            }
        }
    }
}

/**
 * Combines [ReadMapKeyValueRepo] and [WriteMapKeyValueRepo] over the same storage.
 *
 * @param map Mutable entries shared by both delegates.
 * @param locker Coordinates all access through the delegates. Direct map operations bypass this lock.
 */
@Suppress("DELEGATED_MEMBER_HIDES_SUPERTYPE_OVERRIDE")
class MapKeyValueRepo<Key, Value>(
    private val map: MutableMap<Key, Value>,
    private val locker: SmartRWLocker
) : KeyValueRepo<Key, Value>,
    ReadKeyValueRepo<Key, Value> by ReadMapKeyValueRepo(map, locker),
    WriteKeyValueRepo<Key, Value> by WriteMapKeyValueRepo(map, locker) {
    /**
     * Creates a repository with a lock shared by its two delegates.
     *
     * @param map Initial storage, retained and updated in place.
     */
    constructor(map: MutableMap<Key, Value> = mutableMapOf()) : this(map, SmartRWLocker())
    /**
     * Snapshots the keys under a read permit and passes them to [unset] for removal with notifications.
     * A concurrent writer can insert new keys between these steps.
     */
    override suspend fun clear() {
        unset(
            toUnset = locker.withReadAcquire {
                map.keys.toList()
            }
        )
    }
}

/**
 * Exposes this map as live [MapKeyValueRepo] storage. Share [locker] with other users of the map
 * to coordinate access. Direct map writes bypass the repository's change streams.
 */
fun <K, V> MutableMap<K, V>.asKeyValueRepo(locker: SmartRWLocker = SmartRWLocker()): KeyValueRepo<K, V> = MapKeyValueRepo(this, locker)
