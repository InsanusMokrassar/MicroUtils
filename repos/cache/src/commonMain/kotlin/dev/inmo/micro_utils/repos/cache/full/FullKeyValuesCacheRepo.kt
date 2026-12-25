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
import dev.inmo.micro_utils.repos.cache.util.PARTIAL_KVS_CACHE_WARNING
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import dev.inmo.micro_utils.repos.cache.util.refreshCacheKeys
import dev.inmo.micro_utils.repos.cache.util.removeCachedValues
import dev.inmo.micro_utils.repos.cache.util.withBatchedNotifications
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Caches complete lists for individual keys and tracks separately whether all keys have been
 * loaded. Failed updates disable individual hits until a whole-map read, key page or explicit
 * reload installs a complete snapshot. The total value count always comes from the source.
 * This reader alone cannot observe external changes.
 *
 * @param parentRepo Supplies current lists, key pages and the total number of values.
 * @param kvCache Stores one forward-ordered list per key and must retain every key.
 * @param locker Protects cached entries and the flag that enables local collection queries.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use FullKeyValuesCacheRepo with a KeyValuesRepo.")
open class FullReadKeyValuesCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValuesRepo<Key, Value>,
    kvCache: KeyValueRepo<Key, List<Value>>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : ReadKeyValuesRepo<Key, Value>, FullCacheRepo {
    /** Coordinates complete list loads with individual updates and failed write confirmations. */
    internal val snapshot = FullCacheSnapshot(
        storage = kvCache,
        locker = locker,
        load = {
            parentRepo.getAll()
        },
    )

    /** Share mutation tracking with the writer and the source event collector. */
    protected val kvCache: KeyValueRepo<Key, List<Value>> = snapshot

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

    /** Read under [locker] before a miss and again before installing its result. */
    protected val cacheRevision: Long
        get() = snapshot.revision

    /** Never let a delayed miss overwrite an intervening write or a recovered snapshot. */
    protected suspend inline fun <T> doOrTakeAndActualizeWithWriteLock(
        action: KeyValueRepo<Key, List<Value>>.() -> Optional<T>,
        actionElse: ReadKeyValuesRepo<Key, Value>.() -> T,
        actualize: KeyValueRepo<Key, List<Value>>.(T) -> Unit
    ): T {
        val before = locker.withReadAcquire {
            kvCache.action().onPresented {
                return it
            }
            cacheRevision
        }
        val result = parentRepo.actionElse()
        locker.withWriteLock {
            if (before == cacheRevision) kvCache.actualize(result)
        }
        return result
    }

    /** Merge a nonempty list only if no intervening update superseded the source read. */
    protected open suspend fun actualizeKey(k: Key) {
        val before = locker.withReadAcquire {
            cacheRevision
        }
        val values = parentRepo.getAll(k = k)
        if (values.isEmpty()) return

        locker.withWriteLock {
            if (before == cacheRevision) kvCache.set(toSet = mapOf(pair = k to values))
        }
    }

    /** Reload all lists without overwriting updates completed during the source read. */
    protected open suspend fun actualizeAll() {
        snapshot.refresh()
    }

    /** Page distinct cached values. On a miss, request the source page and separately load the whole list. */
    override suspend fun get(k: Key, pagination: Pagination, reversed: Boolean): PaginationResult<Value> {
        return doOrTakeAndActualize(
            action = {
                get(k = k)?.distinct()?.paginate(
                    with = pagination,
                    reversed = reversed,
                ).optionalOrAbsentIfNull
            },
            actionElse = {
                get(
                    k = k,
                    pagination = pagination,
                    reversed = reversed,
                )
            },
            actualize = {
                actualizeKey(k = k)
            },
        )
    }

    /**
     * Keep the first occurrence of each cached value before reversing the result. On a miss,
     * load the list for [k] from the source and cache it if nonempty.
     */
    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> {
        return doOrTakeAndActualizeWithWriteLock(
            action = {
                get(k = k)?.distinct().optionalOrAbsentIfNull
            },
            actionElse = {
                getAll(k = k)
            },
            actualize = {
                if (it.isNotEmpty()) kvCache.set(
                    k = k,
                    v = it,
                )
            },
        ).optionallyReverse(reverse = reversed)
    }

    /**
     * Load the complete source map if needed. [reverseLists] reverses each list of distinct
     * values independently without changing the cached order or the order of keys.
     */
    override suspend fun getAll(reverseLists: Boolean): Map<Key, List<Value>> {
        val lists = snapshot.read {
            getAll()
        }
        return lists.mapValues {
            it.value.distinct().optionallyReverse(reverse = reverseLists)
        }
    }

    /** Use the complete cache's key order for all pages, including the first. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Key> = snapshot.read {
        keys(
            pagination = pagination,
            reversed = reversed,
        )
    }

    /** Ask the source for the total number of key-value pairs even if some lists are already cached. */
    override suspend fun count(): Long = locker.withReadAcquire {
        // Per-key reads can populate only part of the cache.
        parentRepo.count()
    }

    /** Count distinct cached values or check the source and reload the list for a positive count. */
    override suspend fun count(k: Key): Long = doOrTakeAndActualize(
        action = {
            get(k = k)?.toSet()?.size?.toLong()?.takeIf {
                it != 0L
            }.optionalOrAbsentIfNull
        },
        actionElse = {
            count(k = k)
        },
        actualize = {
            if (it != 0L) actualizeKey(k = k)
        },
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

    /** Filter the complete key sequence before reversing and paging it, even on a cache miss. */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Key> = snapshot.read {
        getAllWithNextPaging {
            keys(pagination = it)
        }.filter {
            get(k = it) ?.contains(v) == true
        }.paginate(
            with = pagination,
            reversed = reversed,
        )
    }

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
 * With a [KeyValuesRepo] source, subscriptions start immediately and refresh changed
 * lists by key. A write can finish before the asynchronous refresh reaches the cache.
 *
 * With a write-only source, the wrapper updates the source and then the cache under one
 * write lock. Each external collector buffers pending events without a size limit so it can
 * read the cache during a batch. Direct source writes remain invisible to the cache.
 *
 * @param parentRepo Executes writes and supplies the change streams exposed by this wrapper.
 * @param kvCache Stores distinct values per key in source order.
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
) : WriteKeyValuesRepo<Key, Value> by parentRepo.withBatchedNotifications(), FullCacheRepo {
    /** The source's runtime type determines whether change handlers can read back complete lists. */
    private val writer = parentRepo
    /** Reuse one list adapter when mirroring mutations from a write-only source. */
    private val kvCacheAsKeyValues by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        kvCache.asKeyValuesRepo()
    }

    /** Keep the single-key refresh available to subclasses of this write delegate. */
    protected val refresh: (suspend (Key) -> Unit)? = if (writer is KeyValuesRepo<Key, Value>) {
        { key ->
            locker.withWriteLock {
                writer.refreshCacheKeys(
                    keys = listOf(element = key),
                    cache = kvCache,
                )
            }
        }
    } else {
        null
    }

    /** Only a readable source can supply the current lists for a batch of notifications. */
    private val subscriptions = if (writer is KeyValuesRepo<Key, Value>) {
        writer.observeKeyChanges(
            scope = scope,
            cache = kvCache,
            locker = locker,
        )
    } else {
        null
    }

    /** Subscribe to additions when the source supports reads. */
    protected val onNewJob = subscriptions ?.get(index = 0)

    /** Subscribe to removals when the source supports reads. */
    protected val onRemoveJob = subscriptions ?.get(index = 1)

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

    /** Keep first occurrences in each replacement and remove keys assigned empty lists. */
    override suspend fun set(toSet: Map<Key, List<Value>>) = write {
        set(toSet = toSet)
    }

    /** Append only values absent from their key, in first-seen order. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) = write {
        add(toAdd = toAdd)
    }

    /** Remove the listed values from their keys. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) = write {
        remove(toRemove = toRemove)
    }

    /** Remove [v] from every key without dropping siblings. */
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
 * values. Startup and manual reloads enable complete reads only after every list is installed.
 *
 * Writers on separate stripes may call the source concurrently. A source event subscriber
 * can read this wrapper during a write and may still see the previous cached value.
 *
 * @param kvsRepo Source of lists, mutations and change notifications.
 * @param kvCache Storage for all lists, with one entry per key and no eviction.
 * @param scope Owns the initial load, subscriptions and batch refresh worker.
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
    /** Serialize source writes by key and reject cache hits when confirmation or storage fails. */
    private val writes = CacheWrites(
        cacheLock = locker,
        onCacheFailure = snapshot::invalidateLocked,
    )

    init {
        val initiallyLocked = locker.writeMutex.isLocked
        kvsRepo.observeKeyChanges(
            scope = scope,
            cache = this@FullKeyValuesCacheRepo.kvCache,
            locker = locker,
        )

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

    /** Let the source select its own matches, then evict only matching lists from the local cache. */
    override suspend fun clearWithValue(v: Value) {
        writes.clearWithValue(
            source = kvsRepo,
            cache = kvCache,
            value = v,
        )
    }

    /** Exclude other writers while removing [v] and reloading the remaining lists. */
    override suspend fun removeWithValue(v: Value) {
        writes.update(
            source = {
                kvsRepo.removeWithValue(v = v)
            }
        ) {
            snapshot.refreshLocked()
        }
    }

    /**
     * Load all source entries with the startup write lock already held. Release it in `finally`
     * so a failed load also lets waiting readers and writers proceed.
     */
    protected open suspend fun initialInvalidate() {
        try {
            snapshot.refreshLocked()
        } finally {
            locker.unlockWrite()
        }
    }

    /** Reload outside the cache lock and retry if an update overtook the source snapshot. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }

    /** Apply all confirmed lists in one batch while the caller holds the cache lock. */
    private suspend fun refreshKeys(keys: Set<Key>) {
        kvsRepo.refreshCacheKeys(
            keys = keys,
            cache = kvCache,
        )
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

    /** Remove values before updating all affected lists in one batch under exclusive cache access. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        writes.update(
            keys = toRemove.keys,
            source = {
                kvsRepo.remove(toRemove = toRemove)
            }
        ) {
            kvsRepo.removeCachedValues(
                toRemove = toRemove,
                cache = kvCache,
            )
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
