package dev.inmo.micro_utils.repos.cache.full

import dev.inmo.micro_utils.common.*
import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.launchLoggingDropExceptions
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.*
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.util.ActualizeAllClearMode
import dev.inmo.micro_utils.repos.cache.util.PARTIAL_KVS_CACHE_WARNING
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import dev.inmo.micro_utils.repos.cache.util.refreshCacheKey
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*

/**
 * Caches complete lists for individual keys and tracks separately whether all keys have been
 * loaded. Whole-map reads and key pages can load a complete snapshot. The total value count
 * always comes from the source. This reader alone cannot observe external changes.
 *
 * @param parentRepo Supplies current lists, key pages and the total number of values.
 * @param kvCache Stores one forward-ordered list per key and must retain every key.
 * @param locker Protects cached entries and the flag that enables local collection queries.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use FullKeyValuesCacheRepo with a KeyValuesRepo.")
open class FullReadKeyValuesCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValuesRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, List<Value>>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : ReadKeyValuesRepo<Key, Value>, FullCacheRepo {
    /** Guarded by [locker]. A cached list for one key cannot establish completeness. */
    private var snapshotLoaded = false

    /**
     * Try [action] under a read permit. When it returns an absent result, release the permit,
     * run [actionElse] against the source and pass its result to [actualize] for caching.
     *
     * @return The first present cache result or the source result after the refresh completes.
     */
    protected suspend inline fun <T> doOrTakeAndActualize(
        action: KeyValueRepo<Key, List<Value>>.() -> Optional<T>,
        actionElse: ReadKeyValuesRepo<Key, Value>.() -> T,
        actualize: KeyValueRepo<Key, List<Value>>.(T) -> Unit
    ): T {
        locker.withReadAcquire {
            kvCache.action().onPresented { return it }
        }
        return parentRepo.actionElse().also {
            kvCache.actualize(it)
        }
    }
    /** Use [doOrTakeAndActualize] and hold the write lock only for [actualize] after a cache miss. */
    protected suspend inline fun <T> doOrTakeAndActualizeWithWriteLock(
        action: KeyValueRepo<Key, List<Value>>.() -> Optional<T>,
        actionElse: ReadKeyValuesRepo<Key, Value>.() -> T,
        actualize: KeyValueRepo<Key, List<Value>>.(T) -> Unit
    ): T = doOrTakeAndActualize(
        action = action,
        actionElse = actionElse,
        actualize = { locker.withWriteLock { actualize(it) } }
    )

    /** Merge a non-empty source list for [k] into the cache. An empty result leaves existing entries unchanged. */
    protected open suspend fun actualizeKey(k: Key) {
        kvCache.actualizeAll(locker = locker, clearMode = ActualizeAllClearMode.Never) {
            val values = parentRepo.getAll(k)
            if (values.isEmpty()) emptyMap() else mapOf(k to values)
        }
    }

    /** Fetch the full map outside the lock, then replace the cache and mark the snapshot complete. */
    protected open suspend fun actualizeAll() {
        val snapshot = parentRepo.getAll()
        locker.withWriteLock {
            kvCache.actualizeAll {
                snapshot
            }
            snapshotLoaded = true
        }
    }

    /** Page a cached list locally. On a miss, request the source page and separately load the whole list. */
    override suspend fun get(k: Key, pagination: Pagination, reversed: Boolean): PaginationResult<Value> {
        return doOrTakeAndActualize(
            {
                get(k) ?.paginate(pagination, reversed).optionalOrAbsentIfNull
            },
            { get(k, pagination, reversed) },
            { actualizeKey(k) }
        )
    }

    /**
     * Return a cached list without checking its freshness. On a miss, load the list for [k]
     * from the source and cache it if nonempty. Only the returned list is reversed when requested.
     */
    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> {
        return doOrTakeAndActualizeWithWriteLock(
            {
                get(k).optionalOrAbsentIfNull
            },
            { getAll(k) },
            { if (it.isNotEmpty()) kvCache.set(k, it) }
        ).optionallyReverse(reversed)
    }

    /**
     * Load the complete source map if needed. [reverseLists] reverses each returned list independently
     * without changing the cached order or the order of keys.
     */
    override suspend fun getAll(reverseLists: Boolean): Map<Key, List<Value>> {
        val snapshot = doOrTakeAndActualizeWithWriteLock(
            {
                if (snapshotLoaded) getAll().optional else Optional.absent()
            },
            { getAll() },
            { values ->
                kvCache.actualizeAll(clearMode = ActualizeAllClearMode.BeforeSet) { values }
                snapshotLoaded = true
            }
        )

        return if (reverseLists) {
            snapshot.mapValues { it.value.reversed() }
        } else {
            snapshot
        }
    }

    /** Use the source page and load a full snapshot until the cache can serve all key pages locally. */
    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<Key> {
        return doOrTakeAndActualize(
            {
                if (snapshotLoaded) keys(pagination, reversed).optional else Optional.absent()
            },
            { parentRepo.keys(pagination, reversed) },
            { actualizeAll() }
        )
    }

    /** Ask the source for the total number of value occurrences even if some lists are already cached. */
    override suspend fun count(): Long = locker.withReadAcquire {
        // Per-key reads can populate only part of the cache.
        parentRepo.count()
    }

    /** Use the non-empty cached list's length or check the source and reload the list for a positive count. */
    override suspend fun count(k: Key): Long = doOrTakeAndActualize(
        { (get(k) ?.size ?.toLong() ?.takeIf { it != 0L }).optionalOrAbsentIfNull },
        { count(k) },
        { if (it != 0L) actualizeKey(k) }
    )

    /** Check the source when the cached list lacks [v] and reload that list on a positive result. */
    override suspend fun contains(k: Key, v: Value): Boolean = doOrTakeAndActualize(
        { get(k) ?.contains(v).takeIf { it == true }.optionalOrAbsentIfNull },
        { contains(k, v) },
        { if (it) actualizeKey(k) }
    )

    /** Accept a cached key immediately or check the source and load its list when present. */
    override suspend fun contains(k: Key): Boolean = doOrTakeAndActualize(
        { contains(k).takeIf { it }.optionalOrAbsentIfNull },
        { contains(k) },
        { if (it) actualizeKey(k) }
    )

    /**
     * Filter a complete cached key set by list membership before ordering and paging. Query the
     * source for a partial snapshot or an empty page and refresh all entries on a non-empty result.
     */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = doOrTakeAndActualize(
        {
            if (!snapshotLoaded) return@doOrTakeAndActualize Optional.absent()

            getAllWithNextPaging { keys(it) }.filter { get(it) ?.contains(v) == true }
                .paginate(pagination, reversed).takeIf { it.results.isNotEmpty() }.optionalOrAbsentIfNull
        },
        { keys(v, pagination, reversed) },
        { if (it.results.isNotEmpty()) actualizeAll() }
    )

    /** Reload all lists and enable local key pages and whole-map reads. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}

/** Create a read-only list cache that relies on explicit refreshes for external changes. */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use FullKeyValuesCacheRepo with a KeyValuesRepo.")
fun <Key, Value> ReadKeyValuesRepo<Key, Value>.cached(
    kvCache: KeyValueRepo<Key, List<Value>>,
    locker: SmartRWLocker = SmartRWLocker(),
) = FullReadKeyValuesCacheRepo(this, kvCache, locker)

/**
 * Forwards writes to the source and maintains one ordered list per key in [kvCache].
 *
 * With a [KeyValuesRepo] source, each observed change triggers an asynchronous reload of
 * the affected list. A write can finish before the cache updates. Events emitted before
 * the subscriptions start can be missed, leaving a key absent or stale until a later refresh.
 * Call [invalidate] to reload all lists after a missed event.
 *
 * With a write-only source, the wrapper skips subscriptions and applies each operation to
 * the source and then to the cache under one write lock. Changes made directly to the
 * source remain invisible to the cache.
 *
 * @param parentRepo Executes writes and supplies the change streams exposed by this wrapper.
 * @param kvCache Stores lists in source order, including repeated values.
 * @param scope Runs the change subscriptions only when the source implements [KeyValuesRepo].
 * @param locker Coordinates cache access. Use a lock distinct from the internal locks of
 * the source and cache to avoid acquiring the same write lock twice.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use FullKeyValuesCacheRepo with a KeyValuesRepo.")
open class FullWriteKeyValuesCacheRepo<Key,Value>(
    parentRepo: WriteKeyValuesRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : WriteKeyValuesRepo<Key, Value> by parentRepo, FullCacheRepo {
    /** The source's runtime type determines whether change handlers can read back complete lists. */
    private val writer = parentRepo
    /** Reuse one lazily created list adapter for per-key refreshes and write-only mutations. */
    private val kvCacheAsKeyValues by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        kvCache.asKeyValuesRepo()
    }

    /** Reloads one key under [locker], or is null when the source lacks a read API. */
    protected val refresh: (suspend (Key) -> Unit)? = if (writer is KeyValuesRepo<Key, Value>) {
        { k ->
            locker.withWriteLock {
                storeValues(
                    key = k,
                    values = writer.getAll(k = k),
                )
            }
        }
    } else {
        null
    }

    /** Reloads the current list on each addition. Null for a write-only source. */
    protected val onNewJob = refresh ?.let { refresh ->
        parentRepo.onNewValue.onEach {
            refresh(it.first)
        }.launchIn(scope)
    }
    /** Reloads the remaining list on each removal. Null for a write-only source. */
    protected val onRemoveJob = refresh ?.let { refresh ->
        parentRepo.onValueRemoved.onEach {
            refresh(it.first)
        }.launchIn(scope)
    }

    /** Rereads a cleared key in case it has already been repopulated. Null for a write-only source. */
    private val onDataClearedJob = refresh ?.let { refresh ->
        parentRepo.onDataCleared.onEach {
            refresh(it)
        }.launchIn(scope = scope)
    }

    /** Replace the list through [kvCacheAsKeyValues] or clear [key] when [values] is empty. */
    private suspend fun storeValues(
        key: Key,
        values: List<Value>,
    ) {
        if (values.isEmpty()) {
            kvCacheAsKeyValues.clear(key)
        } else {
            kvCacheAsKeyValues.set(
                k = key,
                v = values,
            )
        }
    }

    /**
     * For a readable source, run the operation once and let notifications refresh the cache.
     * For a write-only source, apply the same operation to [kvCacheAsKeyValues] after the
     * source succeeds. A cache failure propagates without rolling back the source write.
     */
    private val write: suspend (action: suspend WriteKeyValuesRepo<Key, Value>.() -> Unit) -> Unit =
        if (writer is KeyValuesRepo<Key, Value>) {
            suspend { action ->
                writer.action()
            }
        } else {
            suspend { action ->
                locker.withWriteLock {
                    writer.action()
                    kvCacheAsKeyValues.action()
                }
            }
        }

    /** Replace the specified lists in order, preserving duplicates and removing keys assigned empty lists. */
    override suspend fun set(toSet: Map<Key, List<Value>>) = write {
        set(toSet = toSet)
    }

    /** Append each occurrence exactly once. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) = write {
        add(toAdd = toAdd)
    }

    /** Remove all listed occurrences from their keys. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) = write {
        remove(toRemove = toRemove)
    }

    /** Remove all occurrences of [v] without dropping siblings. */
    override suspend fun removeWithValue(v: Value) = write {
        removeWithValue(v = v)
    }

    /** Clear only the requested key. */
    override suspend fun clear(k: Key) = write {
        clear(k = k)
    }

    /** Clear whole lists containing the requested value. */
    override suspend fun clearWithValue(v: Value) = write {
        clearWithValue(v = v)
    }

    /** Chooses at construction whether to reload the source map after clearing the cache. */
    private val invalidator: suspend () -> Unit = if (writer is KeyValuesRepo<Key, Value>) {
        {
            kvCache.clear()
            kvCache.set(
                writer.getAll()
            )
        }
    } else {
        { kvCache.clear() }
    }
    /**
     * Clear [kvCache] under the write lock. If the source implements [KeyValuesRepo], read
     * and store its entire map before releasing the lock. A failed source read propagates
     * and leaves the cache empty. Existing change subscriptions stay active.
     */
    override suspend fun invalidate() {
        locker.withWriteLock {
            invalidator()
        }
    }
}

/**
 * Create a [FullWriteKeyValuesCacheRepo]. A [KeyValuesRepo] source updates [kvCache] through
 * asynchronous notifications and supports a full reload. With a write-only source, the wrapper
 * mirrors only its own writes.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use FullKeyValuesCacheRepo with a KeyValuesRepo.")
fun <Key, Value> WriteKeyValuesRepo<Key, Value>.caching(
    kvCache: KeyValueRepo<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
) = FullWriteKeyValuesCacheRepo(this, kvCache, scope, locker)

/**
 * Caches ordered lists with [FullReadKeyValuesCacheRepo] and mirrors successful writes.
 * Subscriptions start before the optional background load. They queue changed keys for a
 * sequential worker that rereads the current list, so replaying notifications cannot duplicate
 * values. A startup or manual reload preserves the reader's existing snapshot flag. A whole-map
 * read or key page can still trigger a complete load.
 *
 * Writers on separate stripes may call the source concurrently. A source event subscriber
 * can read this wrapper during a write and may still see the previous cached value.
 *
 * @param kvsRepo Source of lists, mutations and change notifications.
 * @param kvCache Storage for all lists, with one entry per key and no eviction.
 * @param scope Owns the initial load, subscriptions and per-key refresh worker.
 * @param skipStartInvalidate Skip the initial load while still subscribing to source changes.
 * @param locker Coordinates reads, writes and refreshes. Its default blocks reads during startup loading.
 */
@Suppress("DEPRECATION")
open class FullKeyValuesCacheRepo<Key,Value>(
    protected val kvsRepo: KeyValuesRepo<Key, Value>,
    kvCache: KeyValueRepo<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(writeIsLocked = !skipStartInvalidate),
) : KeyValuesRepo<Key, Value>,
    FullReadKeyValuesCacheRepo<Key, Value>(kvsRepo, kvCache, locker),
    WriteKeyValuesRepo<Key, Value> by kvsRepo {
    /** Serializes source writes by key and reserves the shared lock for cache updates. */
    private val writes = CacheWrites(cacheLock = locker)

    init {
        val initiallyLocked = locker.writeMutex.isLocked
        kvsRepo.observeKeyChanges(scope = scope) { key ->
            locker.withWriteLock {
                kvsRepo.refreshCacheKey(
                    key = key,
                    cache = kvCache,
                )
            }
        }

        if (!skipStartInvalidate) {
            scope.launchLoggingDropExceptions {
                if (initiallyLocked) {
                    initialInvalidate()
                } else {
                    invalidate()
                }
            }
        }
    }

    /**
     * Read the same page of matching source keys after each batch of clears. Removing entire
     * lists shifts later matches into that page, including keys with other values alongside [v].
     */
    override suspend fun clearWithValue(v: Value) {
        doAllWithCurrentPaging {
            kvsRepo.keys(v, it).also { page ->
                page.results.forEach {
                    clear(k = it)
                }
            }
        }
    }

    /** Exclude other writers while removing [v] and reloading the remaining lists. */
    override suspend fun removeWithValue(v: Value) {
        writes.update(
            source = {
                kvsRepo.removeWithValue(v = v)
            }
        ) {
            kvCache.actualizeAll(parentRepo = kvsRepo)
        }
    }

    /**
     * Load all source entries with the startup write lock already held. Release it in `finally`
     * so a failed load also lets waiting readers and writers proceed.
     */
    protected open suspend fun initialInvalidate() {
        try {
            kvCache.actualizeAll(parentRepo, locker = null)
        } finally {
            locker.unlockWrite()
        }
    }
    /**
     * Hold the write lock while fetching and replacing the full snapshot so change handlers
     * cannot overwrite a list until the snapshot is installed.
     */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        locker.withWriteLock {
            kvCache.actualizeAll(parentRepo = kvsRepo)
        }
    }

    /** Copy the stored lists while holding the write lock, evicting keys cleared by an empty replacement. */
    private suspend fun refreshKeys(keys: Set<Key>) {
        keys.forEach { key ->
            kvsRepo.refreshCacheKey(
                key = key,
                cache = kvCache,
            )
        }
    }

    /** Replace the source lists and reload each affected key after all source events are accepted. */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        writes.update(
            keys = toSet.keys,
            source = {
                kvsRepo.set(toSet = toSet)
            }
        ) {
            refreshKeys(keys = toSet.keys)
        }
    }

    /** Append to the source before locking the cache to mirror its complete updated lists. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        writes.update(
            keys = toAdd.keys,
            source = {
                kvsRepo.add(toAdd = toAdd)
            }
        ) {
            refreshKeys(keys = toAdd.keys)
        }
    }

    /** Remove values before updating cached lists under exclusive cache access. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        writes.update(
            keys = toRemove.keys,
            source = {
                kvsRepo.remove(toRemove = toRemove)
            }
        ) {
            toRemove.forEach { (key, values) ->
                val filtered = values.filterNot { value ->
                    parentRepo.contains(
                        k = key,
                        v = value
                    )
                }.ifEmpty {
                    return@forEach
                }.toSet()
                val resultList = kvCache.get(k = key).orEmpty() - filtered
                if (resultList.isEmpty()) {
                    kvCache.unset(toUnset = listOf(element = key))
                } else {
                    kvCache.set(
                        k = key,
                        v = resultList
                    )
                }
            }
        }
    }

    /** Clear [k] in the source and evict it once the source confirms its absence. */
    override suspend fun clear(k: Key) {
        writes.update(
            keys = listOf(element = k),
            source = {
                kvsRepo.clear(k = k)
            }
        ) {
            if (!parentRepo.contains(k = k)) {
                kvCache.unset(toUnset = listOf(element = k))
            }
        }
    }
}

/**
 * Create a [FullKeyValuesCacheRepo] and start observing source changes in [scope]. The factory's
 * default [locker] allows reads before the optional background load acquires the write lock.
 */
fun <Key, Value> KeyValuesRepo<Key, Value>.fullyCached(
    kvCache: KeyValueRepo<Key, List<Value>> = MapKeyValueRepo(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(),
) = FullKeyValuesCacheRepo(this, kvCache, scope, skipStartInvalidate, locker)

/** Create the same list cache as [fullyCached] with the supplied storage and startup options. */
@Deprecated("Renamed", ReplaceWith("this.fullyCached(kvCache, scope)", "dev.inmo.micro_utils.repos.cache.full.fullyCached"))
fun <Key, Value> KeyValuesRepo<Key, Value>.caching(
    kvCache: KeyValueRepo<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(),
) = FullKeyValuesCacheRepo(this, kvCache, scope, skipStartInvalidate, locker)
