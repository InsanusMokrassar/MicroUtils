package dev.inmo.micro_utils.repos.cache.full

import dev.inmo.micro_utils.common.*
import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.launchLoggingDropExceptions
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Uses individual cached keys immediately unless an update failed. After a failure, reads
 * bypass cached keys until a full reload succeeds. Counts use the source until a complete load.
 * Pages and whole-map queries load a snapshot on demand and use the cache's key order.
 *
 * @param parentRepo Source of missing values and complete snapshots.
 * @param kvCache Storage for all source entries, without eviction.
 * @param locker Protects cache access and the flag that enables local collection queries.
 */
open class FullReadKeyValueCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValueRepo<Key, Value>,
    kvCache: KeyValueRepo<Key, Value>,
    protected val locker: SmartRWLocker = SmartRWLocker()
) : ReadKeyValueRepo<Key, Value>, FullCacheRepo {
    /** Coordinates collection reads with assignments, removals and failed write confirmations. */
    internal val snapshot = FullCacheSnapshot(
        storage = kvCache,
        locker = locker,
        load = {
            parentRepo.getAll()
        },
    )

    /** Shared storage that records mutations during a pending snapshot load. */
    protected val kvCache: KeyValueRepo<Key, Value> = snapshot

    /**
     * Try [action] under a read permit. When it returns an absent result, release the permit,
     * run [actionElse] against the source and pass its result to [actualize] for caching.
     *
     * @return The first present cache result or the source result after the refresh completes.
     */
    protected suspend inline fun <T> doOrTakeAndActualize(
        action: KeyValueRepo<Key, Value>.() -> Optional<T>,
        actionElse: ReadKeyValueRepo<Key, Value>.() -> T,
        actualize: KeyValueRepo<Key, Value>.(T) -> Unit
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
        action: KeyValueRepo<Key, Value>.() -> Optional<T>,
        actionElse: ReadKeyValueRepo<Key, Value>.() -> T,
        actualize: KeyValueRepo<Key, Value>.(T) -> Unit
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

    /** Reload the full map without overwriting writes completed while the source was being read. */
    protected open suspend fun actualizeAll() {
        snapshot.refresh()
    }

    /** Return a non-null cached value or query the source and store any non-null result. */
    override suspend fun get(k: Key): Value? = doOrTakeAndActualizeWithWriteLock(
        { get(k) ?.optional ?: Optional.absent() },
        { get(k) },
        { kvCache.set(k, it ?: return@doOrTakeAndActualizeWithWriteLock) }
    )

    /** Resolve values in the same key order as [keys], including on the first page. */
    override suspend fun values(
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Value> = snapshot.read {
        values(
            pagination = pagination,
            reversed = reversed,
        )
    }

    /** Count source keys until a complete snapshot is available, then count the cached keys. */
    override suspend fun count(): Long = locker.withReadAcquire {
        if (snapshot.loaded) kvCache.count() else parentRepo.count()
    }

    /** Check the source on a cache miss and load its value when the key exists. */
    override suspend fun contains(key: Key): Boolean = doOrTakeAndActualizeWithWriteLock(
        { contains(key).takeIf { it }.optionalOrAbsentIfNull },
        { contains(key) },
        { if (it) parentRepo.get(key) ?.also { kvCache.set(key, it) } }
    )

    /** Read all entries from a complete snapshot, loading one on demand. */
    override suspend fun getAll(): Map<Key, Value> = snapshot.read {
        getAll()
    }

    /** Page in cache order from the first request onward. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Key> = snapshot.read {
        keys(
            pagination = pagination,
            reversed = reversed,
        )
    }

    /** Apply the value filter to the same complete snapshot as the unfiltered page. */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Key> = snapshot.read {
        keys(
            v = v,
            pagination = pagination,
            reversed = reversed,
        )
    }

    /** Replace the snapshot from the source and enable local collection queries. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}

/** Create a [FullReadKeyValueCacheRepo] that populates [kvCache] on demand. */
fun <Key, Value> ReadKeyValueRepo<Key, Value>.cached(
    kvCache: KeyValueRepo<Key, Value>,
    locker: SmartRWLocker = SmartRWLocker()
) = FullReadKeyValueCacheRepo(this, kvCache, locker)

/**
 * Delegates writes to the source and asynchronously reloads changed keys when reads are available.
 * A write-only source supplies assignments and removals directly through its events.
 *
 * @param parentRepo Handles writes and publishes changed entries and removed keys.
 * @param kvCache Storage for the entries observed through the source flows.
 * @param scope Owns the source event collectors.
 * @param locker Coordinates changes with readers sharing [kvCache].
 */
open class FullWriteKeyValueCacheRepo<Key,Value>(
    parentRepo: WriteKeyValueRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    protected val locker: SmartRWLocker = SmartRWLocker()
) : WriteKeyValueRepo<Key, Value> by parentRepo, FullCacheRepo {
    /** Observe the affected keys immediately and refresh them in a single worker. */
    private val subscriptions = parentRepo.observeKeyChanges(
        scope = scope,
        cache = kvCache,
        locker = locker,
    )

    /** Subscription to source assignments. */
    protected val onNewJob = subscriptions[0]

    /** Subscription to source removals, including removals by value. */
    protected val onRemoveJob = subscriptions[1]

    /** Discard all cached entries under the write lock and keep collecting source changes. */
    override suspend fun invalidate() {
        locker.withWriteLock {
            kvCache.clear()
        }
    }
}

/** Collect this repository's change events in [scope] and apply them to [kvCache]. */
fun <Key, Value> WriteKeyValueRepo<Key, Value>.caching(
    kvCache: KeyValueRepo<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default)
) = FullWriteKeyValueCacheRepo(this, kvCache, scope)

/**
 * Combines [FullReadKeyValueCacheRepo] with direct updates of the cache after source writes.
 * Writes made outside this wrapper can leave cached entries stale until [invalidate] reloads
 * them. Pages use a complete snapshot even when the first request follows a single-key read.
 *
 * Writers on separate stripes may call the source concurrently. A source event subscriber
 * can read this wrapper during a write and may still see the previous cached value.
 *
 * @param kvRepo Source of reads and writes.
 * @param kvCache Storage for the full source map, without eviction.
 * @param scope Runs the initial refresh and logs failures.
 * @param skipStartInvalidate Leave existing cache contents in place at construction.
 * @param locker Coordinates cache access. Its constructor default blocks reads during startup loading.
 */
open class FullKeyValueCacheRepo<Key,Value>(
    protected val kvRepo: KeyValueRepo<Key, Value>,
    kvCache: KeyValueRepo<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(writeIsLocked = !skipStartInvalidate),
) : //FullWriteKeyValueCacheRepo<Key,Value>(parentRepo, kvCache, scope),
    KeyValueRepo<Key,Value>,
    WriteKeyValueRepo<Key,Value> by kvRepo,
    FullReadKeyValueCacheRepo<Key, Value>(
        kvRepo,
        kvCache,
        locker
) {
    /** Serialize source writes by key and reject cache hits when confirmation or storage fails. */
    private val writes = CacheWrites(
        cacheLock = locker,
        onCacheFailure = snapshot::invalidateLocked,
    )

    init {
        if (!skipStartInvalidate) {
            scope.launchLoggingDropExceptions {
                if (locker.writeMutex.isLocked) {
                    initialInvalidate()
                } else {
                    invalidate()
                }
            }
        }
    }

    /** Reserve all keys across both removals while allowing source subscribers to read. */
    override suspend fun unsetWithValues(toUnset: List<Value>) {
        writes.update(
            source = {
                kvRepo.unsetWithValues(toUnset = toUnset)
            }
        ) {
            kvCache.unsetWithValues(toUnset = toUnset)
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

    /** Replace the full snapshot while allowing updates during the source read. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }

    /** Exclude overlapping writes across the source clear and the removal of cached entries. */
    override suspend fun clear() {
        writes.update(
            source = {
                kvRepo.clear()
            }
        ) {
            kvCache.clear()
        }
    }

    /** Let subscribers read during source publication, then cache the confirmed assignments. */
    override suspend fun set(toSet: Map<Key, Value>) {
        writes.update(
            keys = toSet.keys,
            source = {
                kvRepo.set(toSet = toSet)
            }
        ) {
            val doSet = mutableMapOf<Key, Value>()
            val doUnset = mutableListOf<Key>()
            toSet.forEach { (k, v) ->
                val actualValue = kvRepo.get(k)
                when {
                    actualValue == null -> doUnset.add(k)
                    else -> doSet[k] = actualValue
                }
            }
            kvCache.set(toSet = doSet)
            kvCache.unset(doUnset)
        }
    }

    /** Evict keys only after deletion and source confirmation, without blocking subscribers. */
    override suspend fun unset(toUnset: List<Key>) {
        writes.update(
            keys = toUnset,
            source = {
                kvRepo.unset(toUnset = toUnset)
            }
        ) {
            kvCache.unset(
                toUnset = toUnset.filter {
                    !parentRepo.contains(key = it)
                }
            )
        }
    }
}

/**
 * Create a [FullKeyValueCacheRepo] and schedule a refresh unless [skipStartInvalidate] is set.
 * The factory's default [locker] allows reads while the snapshot is loading.
 */
fun <Key, Value> KeyValueRepo<Key, Value>.fullyCached(
    kvCache: KeyValueRepo<Key, Value> = MapKeyValueRepo(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker()
) = FullKeyValueCacheRepo(this, kvCache, scope, skipStartInvalidate, locker)

/** Forward to [fullyCached] with the supplied cache and startup options. */
@Deprecated("Renamed", ReplaceWith("this.fullyCached(kvCache, scope)", "dev.inmo.micro_utils.repos.cache.full.fullyCached"))
fun <Key, Value> KeyValueRepo<Key, Value>.cached(
    kvCache: KeyValueRepo<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker()
) = fullyCached(kvCache, scope, skipStartInvalidate, locker)
