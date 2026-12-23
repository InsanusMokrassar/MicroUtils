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
import dev.inmo.micro_utils.repos.cache.util.ActualizeAllClearMode
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*

/**
 * Uses the cache for individual keys immediately. Counts, pages and whole-map queries use the
 * source until a complete snapshot is recorded. A non-empty source page triggers a full load.
 *
 * @param parentRepo Source of missing values and complete snapshots.
 * @param kvCache Storage for all source entries, without eviction.
 * @param locker Protects cache access and the flag that enables local collection queries.
 */
open class FullReadKeyValueCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValueRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, Value>,
    protected val locker: SmartRWLocker = SmartRWLocker()
) : ReadKeyValueRepo<Key, Value>, FullCacheRepo {
    /** Guarded by [locker]. Single-key reads can populate the cache before a full snapshot arrives. */
    private var snapshotLoaded = false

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
    /** Use [doOrTakeAndActualize] and hold the write lock only for [actualize] after a cache miss. */
    protected suspend inline fun <T> doOrTakeAndActualizeWithWriteLock(
        action: KeyValueRepo<Key, Value>.() -> Optional<T>,
        actionElse: ReadKeyValueRepo<Key, Value>.() -> T,
        actualize: KeyValueRepo<Key, Value>.(T) -> Unit
    ): T = doOrTakeAndActualize(
        action = action,
        actionElse = actionElse,
        actualize = { locker.withWriteLock { actualize(it) } }
    )
    /** Fetch the source map first, then replace the cache and mark the snapshot complete under one write lock. */
    protected open suspend fun actualizeAll() {
        val snapshot = parentRepo.getAll()
        locker.withWriteLock {
            kvCache.actualizeAll {
                snapshot
            }
            snapshotLoaded = true
        }
    }

    /** Return a non-null cached value or query the source and store any non-null result. */
    override suspend fun get(k: Key): Value? = doOrTakeAndActualizeWithWriteLock(
        { get(k) ?.optional ?: Optional.absent() },
        { get(k) },
        { kvCache.set(k, it ?: return@doOrTakeAndActualizeWithWriteLock) }
    )

    /** Page cached values once the snapshot is complete. A non-empty source page triggers a full refresh. */
    override suspend fun values(pagination: Pagination, reversed: Boolean): PaginationResult<Value> = doOrTakeAndActualize(
        { if (snapshotLoaded) values(pagination, reversed).optional else Optional.absent() },
        { values(pagination, reversed) },
        { if (it.results.isNotEmpty()) actualizeAll() }
    )

    /** Count source keys until a complete snapshot is available, then count the cached keys. */
    override suspend fun count(): Long = locker.withReadAcquire {
        if (snapshotLoaded) kvCache.count() else parentRepo.count()
    }

    /** Check the source on a cache miss and load its value when the key exists. */
    override suspend fun contains(key: Key): Boolean = doOrTakeAndActualizeWithWriteLock(
        { contains(key).takeIf { it }.optionalOrAbsentIfNull },
        { contains(key) },
        { if (it) parentRepo.get(key) ?.also { kvCache.set(key, it) } }
    )

    /** Use the complete cached map or replace a partial cache with all source entries, even when empty. */
    override suspend fun getAll(): Map<Key, Value> = doOrTakeAndActualizeWithWriteLock(
        { if (snapshotLoaded) getAll().optional else Optional.absent() },
        { getAll() },
        { snapshot ->
            kvCache.actualizeAll(clearMode = ActualizeAllClearMode.BeforeSet) { snapshot }
            snapshotLoaded = true
        }
    )

    /** Page keys in the requested order from the complete cache or load a snapshot after a non-empty source page. */
    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<Key> = doOrTakeAndActualize(
        { if (snapshotLoaded) keys(pagination, reversed).optional else Optional.absent() },
        { keys(pagination, reversed) },
        { if (it.results.isNotEmpty()) actualizeAll() }
    )

    /** Page keys matching [v] in the complete cache. A non-empty source page populates all keys and values. */
    override suspend fun keys(v: Value, pagination: Pagination, reversed: Boolean): PaginationResult<Key> = doOrTakeAndActualize(
        { if (snapshotLoaded) keys(v, pagination, reversed).optional else Optional.absent() },
        { keys(v, pagination, reversed) },
        { if (it.results.isNotEmpty()) actualizeAll() }
    )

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
 * Delegates writes to the source and updates the local map asynchronously from source events.
 * A completed write can precede the corresponding change in the cache.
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
    /** Stores each inserted or replaced value under its reported key. */
    protected val onNewJob = parentRepo.onNewValue.onEach {
        locker.withWriteLock {
            kvCache.set(it.first, it.second)
        }
    }.launchIn(scope)
    /** Evicts each key reported by the source's removal flow. */
    protected val onRemoveJob = parentRepo.onValueRemoved.onEach {
        locker.withWriteLock {
            kvCache.unset(it)
        }
    }.launchIn(scope)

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
 * them. Startup and manual refreshes populate entries without changing the reader's flag for
 * local collection queries. The first whole-map read or non-empty source page sets that flag.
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
    /** Serializes source writes by key and reserves the shared lock for cache updates. */
    private val writes = CacheWrites(cacheLock = locker)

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
            kvCache.actualizeAll(parentRepo, locker = null)
        } finally {
            locker.unlockWrite()
        }
    }
    /** Fetch the source map, then clear and repopulate the cache under the write lock. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        kvCache.actualizeAll(parentRepo, locker)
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
            kvCache.set(
                toSet = toSet.filter {
                    parentRepo.contains(key = it.key)
                }
            )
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
