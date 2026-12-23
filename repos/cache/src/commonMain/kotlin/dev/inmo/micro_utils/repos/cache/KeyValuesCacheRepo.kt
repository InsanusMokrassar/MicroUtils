package dev.inmo.micro_utils.repos.cache

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.*
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.cache.KVCache
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*

/**
 * Stores complete ordered lists for individual keys. The source supplies key pages, counts
 * and whole-repository reads because the cache can hold a subset of the keys.
 *
 * @param parentRepo Supplies the original list order and answers cache misses.
 * @param kvCache Retains lists in forward order, including repeated values.
 * @param locker Coordinates cache access with other readers and writers.
 */
open class ReadKeyValuesCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValuesRepo<Key, Value>,
    protected val kvCache: KVCache<Key, List<Value>>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : ReadKeyValuesRepo<Key,Value> by parentRepo, CommonCacheRepo {
    /** Load the complete list for [k], reverse it when requested, then select [pagination]. */
    override suspend fun get(k: Key, pagination: Pagination, reversed: Boolean): PaginationResult<Value> {
        return getAll(k, reversed).paginate(
            pagination
        )
    }
    /**
     * Cache a non-empty source list on a miss. Reverse only the returned list so later reads
     * retain the source order. An empty result leaves the key absent from the cache.
     */
    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> {
        val values = locker.withReadAcquire {
            kvCache.get(k)
        } ?: parentRepo.getAll(k).also {
            if (it.isEmpty()) return it

            locker.withWriteLock {
                kvCache.set(k, it)
            }
        }

        return values.optionallyReverse(reverse = reversed)
    }
    /**
     * Use the cached list when present. On a miss, a positive source check evicts any entry
     * that appeared during the check so a later read can reload the complete list.
     */
    override suspend fun contains(k: Key, v: Value): Boolean = locker.withReadAcquire {
        kvCache.get(k)
    } ?.contains(v) ?: (parentRepo.contains(k, v).also {
        if (it) {
            locker.withWriteLock {
                kvCache.unset(k) // clear as invalid
            }
        }
    })
    /** Accept a cached key or check the source without loading its list. */
    override suspend fun contains(k: Key): Boolean = locker.withReadAcquire {
        kvCache.contains(k)
    } || parentRepo.contains(k)

    /** Fetch all source lists before replacing the cache under the write lock. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() = kvCache.actualizeAll(parentRepo, locker = locker)
}

/** Cache complete lists on demand and page their values locally using [kvCache]. */
fun <Key, Value> ReadKeyValuesRepo<Key, Value>.cached(
    kvCache: KVCache<Key, List<Value>>,
    locker: SmartRWLocker = SmartRWLocker(),
) = ReadKeyValuesCacheRepo(this, kvCache, locker)

/**
 * Maintains lists loaded by [ReadKeyValuesCacheRepo]. Replacements refresh cached keys before
 * returning. Source events also update entries asynchronously without adding uncached keys.
 *
 * @param parentRepo Handles writes and supplies the current lists after changes.
 * @param kvCache Storage for lists already loaded by the reader.
 * @param scope Owns the subscriptions to additions, removals and clears.
 * @param locker Serializes changes to the cached lists against reads.
 */
open class KeyValuesCacheRepo<Key,Value>(
    parentRepo: KeyValuesRepo<Key, Value>,
    kvCache: KVCache<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
) : ReadKeyValuesCacheRepo<Key,Value>(parentRepo, kvCache, locker), KeyValuesRepo<Key,Value>, WriteKeyValuesRepo<Key,Value> by parentRepo, CommonCacheRepo {
    /** The writable delegate can replace a list without emitting additions for an empty list. */
    private val writer = parentRepo

    /** Refresh stored keys after replacement, including transitions to an empty or absent list. */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        writer.set(toSet = toSet)
        toSet.keys.forEach {
            refreshCachedKey(k = it)
        }
    }

    /** Reload a cached list after an addition so repeated values reflect the current source list. */
    protected val onNewJob = parentRepo.onNewValue.onEach { (k, _) ->
        refreshCachedKey(k = k)
    }.launchIn(scope)

    /** Preserve cache misses and avoid creating an entry for a removed key. */
    private suspend fun refreshCachedKey(k: Key) {
        locker.withWriteLock {
            if (!kvCache.contains(key = k)) return@withWriteLock
            val values = parentRepo.getAll(k = k)
            if (values.isEmpty()) {
                kvCache.unset(toUnset = listOf(element = k))
            } else {
                kvCache.set(
                    k = k,
                    v = values,
                )
            }
        }
    }

    /** Remove all occurrences of the reported value and evict the key if its list becomes empty. */
    protected val onRemoveJob = parentRepo.onValueRemoved.onEach { (k, v) ->
        locker.withWriteLock {
            val remaining = kvCache.get(k)?.minus(setOf(v)) ?: return@onEach
            if (remaining.isEmpty()) {
                kvCache.unset(toUnset = listOf(element = k))
                return@onEach
            }

            kvCache.set(
                k,
                remaining
            )
        }
    }.launchIn(scope)
    /** Evict the entire cached list on a source clear event. */
    protected val onDataClearedJob = parentRepo.onDataCleared.onEach {
        locker.withWriteLock {
            kvCache.unset(it)
        }
    }.launchIn(scope)
}

/** Cache lists on demand and keep loaded keys up to date through change subscriptions in [scope]. */
fun <Key, Value> KeyValuesRepo<Key, Value>.cached(
    kvCache: KVCache<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
) = KeyValuesCacheRepo(this, kvCache, scope, locker)
