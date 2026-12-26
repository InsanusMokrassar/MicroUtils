package dev.inmo.micro_utils.repos.cache.full.direct

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.launchLoggingDropExceptions
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.full.CacheWrites
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow

/**
 * Answers all reads, including misses and empty pages, from the local map under a read permit.
 * Call [invalidate] to load the initial snapshot or refresh it after an external change.
 *
 * @param parentRepo Supplies a complete map on demand.
 * @param kvCache Holds all entries and determines key and value order.
 * @param locker Coordinates local reads and snapshot replacement.
 */
open class DirectFullReadKeyValueCacheRepo<Key, Value>(
    protected val parentRepo: ReadKeyValueRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, Value>,
    protected val locker: SmartRWLocker = SmartRWLocker()
) : DirectFullCacheRepo, ReadKeyValueRepo<Key, Value> {
    /** Read all source entries before taking the write lock to replace the cache. */
    protected open suspend fun actualizeAll() {
        kvCache.actualizeAll(parentRepo, locker)
    }

    /** Return the cached value for [k] or null without consulting the source. */
    override suspend fun get(k: Key): Value? = locker.withReadAcquire {
        kvCache.get(k)
    }

    /** Page cached values in the requested direction using the cache's ordering. */
    override suspend fun values(pagination: Pagination, reversed: Boolean): PaginationResult<Value> = locker.withReadAcquire {
        kvCache.values(pagination, reversed)
    }

    /** Count keys currently present in the local map. */
    override suspend fun count(): Long = locker.withReadAcquire {
        kvCache.count()
    }

    /** Test key membership in the current snapshot, including keys with nullable values. */
    override suspend fun contains(key: Key): Boolean = locker.withReadAcquire {
        kvCache.contains(key)
    }

    /** Read the entire local map under a read permit. */
    override suspend fun getAll(): Map<Key, Value> = locker.withReadAcquire {
        kvCache.getAll()
    }

    /** Page cached keys in the requested direction, retaining the cache's total key count. */
    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<Key> = locker.withReadAcquire {
        kvCache.keys(pagination, reversed)
    }

    /** Use the cache's value filter to page keys whose stored value equals [v]. */
    override suspend fun keys(v: Value, pagination: Pagination, reversed: Boolean): PaginationResult<Key> = locker.withReadAcquire {
        kvCache.keys(v, pagination, reversed)
    }

    /** Replace all local entries from [parentRepo], leaving them intact if the source read fails. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}

/** Read exclusively from [kvCache]. Call [DirectFullReadKeyValueCacheRepo.invalidate] to load it. */
fun <Key, Value> ReadKeyValueRepo<Key, Value>.directlyCached(
    kvCache: KeyValueRepo<Key, Value>,
    locker: SmartRWLocker = SmartRWLocker()
) = DirectFullReadKeyValueCacheRepo(this, kvCache, locker)

/**
 * Delegates writes to the source and observes changes immediately. A readable source supplies
 * the latest value for each changed key. A write can finish before the cache is refreshed.
 *
 * @param parentRepo Executes writes and publishes the changes.
 * @param kvCache Storage shared with readers that use the local snapshot.
 * @param locker Serializes event updates with readers and other writers.
 * @param scope Owns both change subscriptions.
 */
open class DirectFullWriteKeyValueCacheRepo<Key, Value>(
    protected val parentRepo: WriteKeyValueRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, Value>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) : DirectFullCacheRepo, WriteKeyValueRepo<Key, Value> by parentRepo {
    /** Source events for additions and replacements, forwarded independently of cache updates. */
    override val onNewValue: Flow<Pair<Key, Value>>
        get() = parentRepo.onNewValue
    /** Removed keys as reported by the source. */
    override val onValueRemoved: Flow<Key>
        get() = parentRepo.onValueRemoved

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

    /** Clear the local map under the write lock and keep collecting later changes. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        locker.withWriteLock {
            kvCache.clear()
        }
    }

    /** Ask the source to remove matching entries and let the observer refresh affected keys. */
    override suspend fun unsetWithValues(toUnset: List<Value>) = parentRepo.unsetWithValues(toUnset)
}

/** Mirror source change events to [kvCache] for the lifetime of [scope]. */
fun <Key, Value> WriteKeyValueRepo<Key, Value>.directlyCached(
    kvCache: KeyValueRepo<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default)
) = DirectFullWriteKeyValueCacheRepo(this, kvCache, scope = scope)

/**
 * Serves reads from the local snapshot and mirrors writes through both method calls and source
 * events. The initial refresh runs in the background unless skipped. Removal by value relies on
 * the event collector, so its effects can reach the cache after the call returns.
 *
 * Writers on separate stripes may call the source concurrently. A source event subscriber
 * can read this wrapper during a write and may still see the previous cached value.
 *
 * @param kvRepo Source of snapshots, writes and notifications.
 * @param kvCache Holds all entries used for reads, with no eviction.
 * @param scope Owns the initial refresh and change subscriptions.
 * @param skipStartInvalidate Keep existing cache contents and start only the subscriptions.
 * @param locker Coordinates cache access. Its constructor default blocks reads during startup loading.
 */
open class DirectFullKeyValueCacheRepo<Key, Value>(
    protected val kvRepo: KeyValueRepo<Key, Value>,
    kvCache: KeyValueRepo<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(writeIsLocked = !skipStartInvalidate),
) : DirectFullCacheRepo,
    KeyValueRepo<Key, Value> ,
    WriteKeyValueRepo<Key, Value> by DirectFullWriteKeyValueCacheRepo(
        kvRepo,
        kvCache,
        locker,
        scope
    ),
    DirectFullReadKeyValueCacheRepo<Key, Value>(kvRepo, kvCache, locker) {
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
    /** Load the current source map before replacing the local snapshot under the write lock. */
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

    /** The removal subscription reloads affected keys after the source publishes its events. */
    override suspend fun unsetWithValues(toUnset: List<Value>) {
        writes.updateSource {
            kvRepo.unsetWithValues(toUnset = toUnset)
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
 * Create a [DirectFullKeyValueCacheRepo] backed by [kvCache]. The factory's default [locker]
 * allows reads before the optional asynchronous startup load finishes.
 */
fun <Key, Value> KeyValueRepo<Key, Value>.directlyFullyCached(
    kvCache: KeyValueRepo<Key, Value> = MapKeyValueRepo(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker()
) = DirectFullKeyValueCacheRepo(this, kvCache, scope, skipStartInvalidate, locker)
