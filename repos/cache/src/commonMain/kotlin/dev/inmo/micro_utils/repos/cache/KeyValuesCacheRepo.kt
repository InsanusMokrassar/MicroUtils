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

open class ReadKeyValuesCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValuesRepo<Key, Value>,
    protected val kvCache: KVCache<Key, List<Value>>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : ReadKeyValuesRepo<Key,Value> by parentRepo, CommonCacheRepo {
    /** Let [getAll] acquire the cache lock so a miss can safely populate the cache before paging. */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Value> = getAll(
        k = k,
        reversed = reversed,
    ).paginate(with = pagination)

    /** Cache nonempty lists in source order. Empty results leave key existence checks to the source. */
    override suspend fun getAll(
        k: Key,
        reversed: Boolean,
    ): List<Value> {
        val values = locker.withReadAcquire {
            kvCache.get(k = k)
        } ?: parentRepo.getAll(k = k).also {
            if (it.isEmpty()) return it

            locker.withWriteLock {
                kvCache.set(
                    k = k,
                    v = it,
                )
            }
        }

        return values.optionallyReverse(reverse = reversed)
    }

    override suspend fun contains(k: Key, v: Value): Boolean = locker.withReadAcquire {
        kvCache.get(k)
    } ?.contains(v) ?: (parentRepo.contains(k, v).also {
        if (it) {
            locker.withWriteLock {
                kvCache.unset(k) // clear as invalid
            }
        }
    })
    override suspend fun contains(k: Key): Boolean = locker.withReadAcquire {
        kvCache.contains(k)
    } || parentRepo.contains(k)

    @OverrideRequireManualInvalidation
    override suspend fun invalidate() = kvCache.actualizeAll(parentRepo, locker = locker)
}

fun <Key, Value> ReadKeyValuesRepo<Key, Value>.cached(
    kvCache: KVCache<Key, List<Value>>,
    locker: SmartRWLocker = SmartRWLocker(),
) = ReadKeyValuesCacheRepo(this, kvCache, locker)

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

    /** Reload cached keys because both additions and replacements publish new values. */
    protected val onNewJob = parentRepo.onNewValue.onEach { (k, _) ->
        refreshCachedKey(k = k)
    }.launchIn(scope = scope)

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

    /** A single removal can delete several equal values or the final value of a key. */
    protected val onRemoveJob = parentRepo.onValueRemoved.onEach { (k, v) ->
        locker.withWriteLock {
            val remaining = kvCache.get(k = k)?.minus(setOf(element = v)) ?: return@onEach
            if (remaining.isEmpty()) {
                kvCache.unset(toUnset = listOf(element = k))
                return@onEach
            }

            kvCache.set(
                k = k,
                v = remaining,
            )
        }
    }.launchIn(scope = scope)

    protected val onDataClearedJob = parentRepo.onDataCleared.onEach {
        locker.withWriteLock {
            kvCache.unset(it)
        }
    }.launchIn(scope)
}

fun <Key, Value> KeyValuesRepo<Key, Value>.cached(
    kvCache: KVCache<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
) = KeyValuesCacheRepo(this, kvCache, scope, locker)
