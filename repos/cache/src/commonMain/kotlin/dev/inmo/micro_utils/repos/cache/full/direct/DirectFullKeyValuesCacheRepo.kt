package dev.inmo.micro_utils.repos.cache.full.direct

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.launchLoggingDropExceptions
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.*
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.full.CacheWrites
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
 * Serves every read under a read permit from the lists currently in [kvCache]. A cache miss
 * appears as an absent key. Call [invalidate] to populate an initially empty cache.
 *
 * @param parentRepo Supplies snapshots and individual lists for explicit refreshes.
 * @param kvCache Holds a complete ordered list per key, including repeated values.
 * @param locker Coordinates local lookups and snapshot replacement.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use DirectFullKeyValuesCacheRepo with a KeyValuesRepo.")
open class DirectFullReadKeyValuesCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValuesRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, List<Value>>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : ReadKeyValuesRepo<Key, Value>, DirectFullCacheRepo {
    /** Write the current source list for [k], even when empty, leaving other keys in place. */
    protected open suspend fun actualizeKey(k: Key) {
        kvCache.actualizeAll(locker = locker, clearMode = ActualizeAllClearMode.Never) {
            mapOf(k to parentRepo.getAll(k))
        }
    }

    /** Read the source map outside the write lock and replace all cached lists under that lock. */
    protected open suspend fun actualizeAll() {
        kvCache.actualizeAll(parentRepo, locker = locker)
    }

    /** Page the cached list in the requested direction or return an empty page with the requested bounds. */
    override suspend fun get(k: Key, pagination: Pagination, reversed: Boolean): PaginationResult<Value> {
        return locker.withReadAcquire {
            kvCache.get(k) ?.paginate(pagination, reversed) ?: emptyPaginationResult(pagination)
        }
    }

    /** Return the cached list for [k] in the requested order or an empty list on a miss, without a source lookup. */
    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> {
        return locker.withReadAcquire {
            kvCache.get(k) ?.optionallyReverse(reversed)
        } ?: emptyList()
    }

    /** Read the cached map and reverse each list independently when [reverseLists] is set. */
    override suspend fun getAll(reverseLists: Boolean): Map<Key, List<Value>> {
        return locker.withReadAcquire {
            kvCache.getAll().takeIf { it.isNotEmpty() } ?.let {
                if (reverseLists) {
                    it.mapValues { it.value.reversed() }
                } else {
                    it
                }
            }
        } ?: emptyMap()
    }
    /** Use cache key pagination directly, including the total key count on empty pages. */
    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<Key> {
        return locker.withReadAcquire {
            kvCache.keys(pagination, reversed)
        }
    }

    /** Sum the lengths of all cached lists so repeated values contribute once per occurrence. */
    override suspend fun count(): Long = locker.withReadAcquire {
        kvCache.getAll().values.sumOf { it.size.toLong() }
    }

    /** Count cached occurrences for [k] and return zero for an absent list. */
    override suspend fun count(k: Key): Long = locker.withReadAcquire { kvCache.get(k) ?.size } ?.toLong() ?: 0L

    /** Check for any occurrence of [v] in the cached list for [k]. */
    override suspend fun contains(k: Key, v: Value): Boolean = locker.withReadAcquire { kvCache.get(k) ?.contains(v) } == true

    /** Check whether the local map holds an entry for [k], regardless of list length. */
    override suspend fun contains(k: Key): Boolean = locker.withReadAcquire { kvCache.contains(k) }

    /** Scan all cached keys and filter by list membership before reversing or paging the matching keys. */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> {
        return locker.withReadAcquire {
            getAllWithNextPaging { kvCache.keys(it) }.filter { kvCache.get(it)?.contains(v) == true }
                .paginate(pagination, reversed)
        }
    }

    /** Replace the local snapshot with all source lists in their original order. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}

/** Read exclusively from [kvCache]. Explicit invalidation loads this repository's lists. */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use DirectFullKeyValuesCacheRepo with a KeyValuesRepo.")
fun <Key, Value> ReadKeyValuesRepo<Key, Value>.directlyCached(
    kvCache: KeyValueRepo<Key, List<Value>>,
    locker: SmartRWLocker = SmartRWLocker(),
) = DirectFullReadKeyValuesCacheRepo(this, kvCache, locker)

/**
 * Forwards writes to the source and maintains one ordered list per key in [kvCache].
 *
 * With a [KeyValuesRepo] source, each observed change triggers an asynchronous reload of
 * the affected list. A write can finish before the cache updates. Events emitted before
 * the subscriptions start can be missed, leaving a key absent or stale until a later refresh.
 *
 * With a write-only source, the wrapper skips subscriptions and applies each operation to
 * the source and then to the cache under one write lock. Changes made directly to the
 * source remain invisible to the cache.
 *
 * [invalidate] only clears the cache. A [DirectFullReadKeyValuesCacheRepo] sharing this cache
 * can load a complete snapshot through its own [DirectFullReadKeyValuesCacheRepo.invalidate].
 *
 * @param parentRepo Executes writes and supplies the change streams exposed by this wrapper.
 * @param kvCache Stores lists in source order, including repeated values.
 * @param scope Runs the change subscriptions only when the source implements [KeyValuesRepo].
 * @param locker Coordinates cache access. Use a lock distinct from the internal locks of
 * the source and cache to avoid acquiring the same write lock twice.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use DirectFullKeyValuesCacheRepo with a KeyValuesRepo.")
open class DirectFullWriteKeyValuesCacheRepo<Key,Value>(
    parentRepo: WriteKeyValuesRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : WriteKeyValuesRepo<Key, Value> by parentRepo, DirectFullCacheRepo {
    /** The source's runtime type determines whether change handlers can read back complete lists. */
    private val writer = parentRepo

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

    /** Store the current ordered list directly in [kvCache], evicting [key] when [values] is empty. */
    private suspend fun storeValues(
        key: Key,
        values: List<Value>,
    ) {
        if (values.isEmpty()) {
            kvCache.unset(toUnset = listOf(element = key))
        } else {
            kvCache.set(
                k = key,
                v = values,
            )
        }
    }

    /**
     * For a readable source, run the operation once and let notifications refresh the cache.
     * For a write-only source, apply the same operation to a list view of [kvCache] after the
     * source succeeds. A cache failure propagates without rolling back the source write.
     */
    private val write: suspend (action: suspend WriteKeyValuesRepo<Key, Value>.() -> Unit) -> Unit =
        if (writer is KeyValuesRepo<Key, Value>) {
            suspend { action ->
                writer.action()
            }
        } else {
            val kvCacheAsKeyValuesRepo = kvCache.asKeyValuesRepo()
            suspend { action ->
                locker.withWriteLock {
                    writer.action()
                    kvCacheAsKeyValuesRepo.action()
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

    /**
     * Clear [kvCache] under the write lock without reading the source. Existing subscriptions
     * stay active and can repopulate individual keys when they receive changes.
     */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        locker.withWriteLock {
            kvCache.clear()
        }
    }
}

/**
 * Create a [DirectFullWriteKeyValuesCacheRepo]. A [KeyValuesRepo] source updates [kvCache]
 * through asynchronous notifications. With a write-only source, the wrapper mirrors only its own writes.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use DirectFullKeyValuesCacheRepo with a KeyValuesRepo.")
fun <Key, Value> WriteKeyValuesRepo<Key, Value>.directlyCached(
    kvCache: KeyValueRepo<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
) = DirectFullWriteKeyValuesCacheRepo(this, kvCache, scope, locker)

/**
 * Serves every read from the cache and mirrors successful writes. Subscriptions
 * start before the optional initial load and queue changed keys for a sequential worker.
 * The worker reloads the current source list for each key so duplicate notifications do
 * not append extra values.
 *
 * Writers on separate stripes may call the source concurrently. A source event subscriber
 * can read this wrapper during a write and may still see the previous cached value.
 *
 * @param kvsRepo Source of complete lists, writes and change notifications.
 * @param kvCache Storage for all lists, with no eviction.
 * @param scope Owns the initial refresh, subscriptions and per-key refresh worker.
 * @param skipStartInvalidate Skip loading while still subscribing to source changes.
 * @param locker Coordinates reads, writes and refreshes. Its default blocks reads during startup loading.
 */
@Suppress("DEPRECATION")
open class DirectFullKeyValuesCacheRepo<Key,Value>(
    protected val kvsRepo: KeyValuesRepo<Key, Value>,
    kvCache: KeyValueRepo<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(writeIsLocked = !skipStartInvalidate),
) : KeyValuesRepo<Key, Value>,
    DirectFullReadKeyValuesCacheRepo<Key, Value>(kvsRepo, kvCache, locker),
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
 * Create a [DirectFullKeyValuesCacheRepo] backed by [kvCache]. The factory's default [locker]
 * can allow reads before the optional background refresh acquires the write lock.
 */
fun <Key, Value> KeyValuesRepo<Key, Value>.directlyFullyCached(
    kvCache: KeyValueRepo<Key, List<Value>> = MapKeyValueRepo(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(),
) = DirectFullKeyValuesCacheRepo(this, kvCache, scope, skipStartInvalidate, locker)
