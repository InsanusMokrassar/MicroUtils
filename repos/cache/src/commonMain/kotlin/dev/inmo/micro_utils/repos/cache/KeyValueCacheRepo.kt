package dev.inmo.micro_utils.repos.cache

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.doWithoutCancellation
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.cache.CacheRevision
import dev.inmo.micro_utils.repos.cache.cache.KVCache
import dev.inmo.micro_utils.repos.cache.util.applyCacheBatch
import dev.inmo.micro_utils.repos.cache.util.changedKeys
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import dev.inmo.micro_utils.repos.cache.util.refreshCacheBatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.yield

/**
 * Caches individual values on demand. Key pages and counts come from the source so cache eviction
 * does not change which keys appear on a page. Wrappers sharing a cache must also share
 * [locker] and [KVCache.cacheRevision] to reject each other's delayed fills.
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
    /** Guarded by [locker]. A change invalidates all pending fills, even for absent keys. */
    internal val revision = kvCache.cacheRevision ?: CacheRevision()

    /** Return the value read on a miss, but cache it only if no change overtook the read. */
    override suspend fun get(k: Key): Value? {
        val before = locker.withReadAcquire {
            kvCache.get(k = k)?.let {
                return it
            }
            revision.current
        }

        val value = parentRepo.get(k = k) ?: return null
        locker.withWriteLock {
            if (before == revision.current) {
                kvCache.set(
                    k = k,
                    v = value,
                )
            }
        }
        return value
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
     * Trust a cache whose size matches the source count. Otherwise return the full source map
     * and merge it only if no change overtook the read. Equal counts cannot detect external
     * replacements pending notification.
     */
    override suspend fun getAll(): Map<Key, Value> {
        val (before, cached) = locker.withReadAcquire {
            revision.current to kvCache.getAll()
        }
        if (cached.size.toLong() == count()) return cached

        val entries = parentRepo.getAll()
        locker.withWriteLock {
            if (before == revision.current) {
                kvCache.set(toSet = entries)
            }
        }
        return entries
    }

    /** Evict even preloaded entries outside a bounded cache's write queue. Requires the write lock. */
    internal suspend fun evictAll() {
        kvCache.unset(toUnset = kvCache.getAll().keys.toList())
    }

    /** Load before eviction and retry if a write or a background refresh overtook the load. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        while (true) {
            val before = locker.withReadAcquire {
                revision.current
            }
            val entries = parentRepo.getAll()
            locker.withWriteLock {
                if (before == revision.current) {
                    revision.current++
                    evictAll()
                    kvCache.set(toSet = entries)
                    return
                }
            }
            yield()
        }
    }
}

/** Cache single-key reads in [kvCache] while preserving this repository's key pagination. */
fun <Key, Value> ReadKeyValueRepo<Key, Value>.cached(
    kvCache: KVCache<Key, Value>,
    locker: SmartRWLocker = SmartRWLocker(),
) = ReadKeyValueCacheRepo(this, kvCache, locker)

/**
 * Writes through this wrapper evict affected entries before returning, including on partial
 * failure. Readers can still use the cache while the source publishes the write. Changes
 * made directly to the source arrive asynchronously through its notifications.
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
    /** Load each batch outside the lock. A conflicting write makes the resolved keys unsafe to fill. */
    private val subscriptions = observeKeyChanges(
        scope = scope,
        keys = kvRepo.changedKeys(),
    ) { keys ->
        val before = locker.withReadAcquire {
            revision.current
        }
        refreshCacheBatch(
            keys = keys,
            background = true,
            read = kvRepo::get,
        ) { toSet, toUnset ->
            locker.withWriteLock {
                val current = before == revision.current
                revision.current++
                if (current) {
                    kvCache.applyCacheBatch(
                        toSet = toSet,
                        toUnset = toUnset,
                    )
                } else {
                    kvCache.unset(toUnset = toUnset + toSet.keys)
                }
            }
        }
    }

    /** Subscription to source assignments. */
    protected val onNewJob = subscriptions[0]

    /** Subscription to source removals, including removals by value. */
    protected val onRemoveJob = subscriptions[1]

    /**
     * The source can change before failing or being cancelled. Finish eviction in either case
     * and preserve the original failure if the cache also fails.
     */
    private suspend fun writeAndEvict(
        write: suspend () -> Unit,
        evict: suspend () -> Unit,
    ) {
        val result = runCatching {
            write()
        }
        try {
            doWithoutCancellation {
                locker.withWriteLock {
                    revision.current++
                    evict()
                }
            }
        } catch (failure: Throwable) {
            val writeFailure = result.exceptionOrNull() ?: throw failure
            writeFailure.addSuppressed(exception = failure)
        }
        result.getOrThrow()
    }

    /** Evict assignments so the next read sees the value actually stored by the source. */
    override suspend fun set(toSet: Map<Key, Value>) = writeAndEvict(
        write = {
            kvRepo.set(toSet = toSet)
        },
    ) {
        kvCache.unset(toUnset = toSet.keys.toList())
    }

    /** Drop all requested keys even when the source only completed part of the removal. */
    override suspend fun unset(toUnset: List<Key>) = writeAndEvict(
        write = {
            kvRepo.unset(toUnset = toUnset)
        },
    ) {
        kvCache.unset(toUnset = toUnset)
    }

    /** Pending external replacements make it impossible to identify removed keys from cached values. */
    override suspend fun unsetWithValues(toUnset: List<Value>) = writeAndEvict(
        write = {
            kvRepo.unsetWithValues(toUnset = toUnset)
        },
    ) {
        if (toUnset.isNotEmpty()) evictAll()
    }

    /** Remove all cached entries and reject any fills started before the source was cleared. */
    override suspend fun clear() = writeAndEvict(
        write = {
            kvRepo.clear()
        },
        evict = ::evictAll,
    )
}

/** Cache reads on demand and mirror this repository's changes in [scope]. */
fun <Key, Value> KeyValueRepo<Key, Value>.cached(
    kvCache: KVCache<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
) = KeyValueCacheRepo(this, kvCache, scope, locker)
