package dev.inmo.micro_utils.repos.cache

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.cache.KVCache
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Caches individual values on demand. Key pages and counts come from the source so cache eviction
 * does not change which keys appear on a page.
 *
 * @param parentRepo Source for missing values, key order and collection size.
 * @param kvCache Local storage for values already retrieved.
 * @param locker Coordinates cache reads and updates with other wrappers.
 */
open class ReadKeyValueCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValueRepo<Key, Value>,
    protected val kvCache: KVCache<Key, Value>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : ReadKeyValueRepo<Key,Value> by parentRepo, CommonCacheRepo {
    /** Use a non-null cached value or fetch it from the source, caching only a non-null result. */
    override suspend fun get(k: Key): Value? = locker.withReadAcquire {
        kvCache.get(k)
    } ?: parentRepo.get(k) ?.also {
        locker.withWriteLock {
            kvCache.set(k, it)
        }
    }
    /** Check local membership first, then ask the source without loading the value. */
    override suspend fun contains(key: Key): Boolean = locker.withReadAcquire {
        kvCache.contains(key)
    } || parentRepo.contains(key)

    /**
     * Resolve the source's key page through [get] without holding an outer read permit. The page
     * retains the source key count and skips keys whose values resolve to null.
     */
    override suspend fun values(pagination: Pagination, reversed: Boolean): PaginationResult<Value> {
        return keys(pagination, reversed).changeResultsUnchecked {
            results.mapNotNull {
                get(it)
            }
        }
    }

    /**
     * Trust a cache whose size matches the source count. Otherwise merge the full source map into
     * the cache and return it. Equal counts cannot detect replacements or stale keys.
     */
    override suspend fun getAll(): Map<Key, Value> = locker.withReadAcquire {
        kvCache.getAll()
    }.takeIf {
        it.size.toLong() == count()
    } ?: parentRepo.getAll().also {
        locker.withWriteLock {
            kvCache.set(it)
        }
    }

    /** Load all source entries before clearing and repopulating the cache under the write lock. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() = kvCache.actualizeAll(parentRepo, locker = locker)
}

/** Cache single-key reads in [kvCache] while preserving this repository's key pagination. */
fun <Key, Value> ReadKeyValueRepo<Key, Value>.cached(
    kvCache: KVCache<Key, Value>,
    locker: SmartRWLocker = SmartRWLocker(),
) = ReadKeyValueCacheRepo(this, kvCache, locker)

/**
 * Adds source writes to [ReadKeyValueCacheRepo]. Subscribe immediately and reload changed keys
 * asynchronously. A read immediately after a write may still see the previous cached value.
 *
 * @param kvRepo Handles writes and publishes the changes observed by the cache.
 * @param kvCache Storage shared by lookups and change collectors.
 * @param scope Controls the lifetime of both subscriptions.
 * @param locker Coordinates cache access across reads and change collectors.
 */
open class KeyValueCacheRepo<Key,Value>(
    protected val kvRepo: KeyValueRepo<Key, Value>,
    kvCache: KVCache<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
) : ReadKeyValueCacheRepo<Key,Value>(kvRepo, kvCache, locker), KeyValueRepo<Key,Value>, WriteKeyValueRepo<Key, Value> by kvRepo, CommonCacheRepo {
    /** Observe the affected keys immediately and refresh them in a single worker. */
    private val subscriptions = kvRepo.observeKeyChanges(
        scope = scope,
        cache = kvCache,
        locker = locker,
    )

    /** Subscription to source assignments. */
    protected val onNewJob = subscriptions[0]

    /** Subscription to source removals, including removals by value. */
    protected val onRemoveJob = subscriptions[1]

    /** Clear the source first, then clear the cache directly before returning. */
    override suspend fun clear() {
        kvRepo.clear()
        locker.withWriteLock {
            kvCache.clear()
        }
    }
}

/** Cache reads on demand and mirror this repository's changes in [scope]. */
fun <Key, Value> KeyValueRepo<Key, Value>.cached(
    kvCache: KVCache<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
) = KeyValueCacheRepo(this, kvCache, scope, locker)
