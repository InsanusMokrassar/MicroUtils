package dev.inmo.micro_utils.repos.cache.full.direct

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

/** A read-only source cannot notify the cache about changes. */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use DirectFullKeyValuesCacheRepo with a KeyValuesRepo.")
open class DirectFullReadKeyValuesCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValuesRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, List<Value>>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : ReadKeyValuesRepo<Key, Value>, DirectFullCacheRepo {
    protected open suspend fun actualizeKey(k: Key) {
        kvCache.actualizeAll(locker = locker, clearMode = ActualizeAllClearMode.Never) {
            mapOf(k to parentRepo.getAll(k))
        }
    }

    protected open suspend fun actualizeAll() {
        kvCache.actualizeAll(parentRepo, locker = locker)
    }

    /** Traverse cached values in the requested direction before selecting a page. */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Value> = locker.withReadAcquire {
        kvCache.get(k = k)?.paginate(
            with = pagination,
            reversed = reversed,
        ) ?: emptyPaginationResult(basePagination = pagination)
    }

    override suspend fun getAll(k: Key, reversed: Boolean): List<Value> {
        return locker.withReadAcquire {
            kvCache.get(k) ?.optionallyReverse(reversed)
        } ?: emptyList()
    }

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

    /** Keep the requested bounds and total from the cache even when the page contains no keys. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = locker.withReadAcquire {
        kvCache.keys(
            pagination = pagination,
            reversed = reversed
        )
    }

    override suspend fun count(): Long = locker.withReadAcquire {
        kvCache.getAll().values.sumOf { it.size.toLong() }
    }

    override suspend fun count(k: Key): Long = locker.withReadAcquire { kvCache.get(k) ?.size } ?.toLong() ?: 0L

    override suspend fun contains(k: Key, v: Value): Boolean = locker.withReadAcquire { kvCache.get(k) ?.contains(v) } == true

    override suspend fun contains(k: Key): Boolean = locker.withReadAcquire { kvCache.contains(k) }

    /** Filter cached keys before applying direction and page bounds. */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = locker.withReadAcquire {
        getAllWithNextPaging {
            kvCache.keys(pagination = it)
        }.filter {
            kvCache.get(k = it)?.contains(element = v) == true
        }.paginate(
            with = pagination,
            reversed = reversed,
        )
    }

    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}

/** Create a read-only cache without automatic source notifications. */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use DirectFullKeyValuesCacheRepo with a KeyValuesRepo.")
fun <Key, Value> ReadKeyValuesRepo<Key, Value>.directlyCached(
    kvCache: KeyValueRepo<Key, List<Value>>,
    locker: SmartRWLocker = SmartRWLocker(),
) = DirectFullReadKeyValuesCacheRepo(this, kvCache, locker)

/** A write-only source cannot supply the current list after an external write. */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use DirectFullKeyValuesCacheRepo with a KeyValuesRepo.")
open class DirectFullWriteKeyValuesCacheRepo<Key,Value>(
    parentRepo: WriteKeyValuesRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    protected val locker: SmartRWLocker = SmartRWLocker(),
) : WriteKeyValuesRepo<Key, Value> by parentRepo, DirectFullCacheRepo {
    /** The write delegate can replace an entire list while publishing only its new values. */
    private val writer = parentRepo

    /** Replace a cached list under the write lock, evicting keys whose final value disappeared. */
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

    /** Mirror successful writes directly when the source has no read API to reconcile its notifications. */
    private suspend fun write(
        action: suspend WriteKeyValuesRepo<Key, Value>.() -> Unit
    ) {
        writer.action()
        if (writer !is KeyValuesRepo<Key, Value>) {
            locker.withWriteLock {
                kvCache.asKeyValuesRepo().action()
            }
        }
    }

    /** Mirror the replacement after success, including empty lists and repeated values. */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        writer.set(toSet = toSet)
        locker.withWriteLock {
            toSet.forEach { (key, values) ->
                storeValues(
                    key = key,
                    values = values.toList(),
                )
            }
        }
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

    /** Delayed events from readable sources must reproduce the current list, including any later writes. */
    private suspend fun refresh(key: Key) {
        if (writer !is KeyValuesRepo<Key, Value>) return
        locker.withWriteLock {
            storeValues(
                key = key,
                values = writer.getAll(k = key),
            )
        }
    }

    /** Reconcile additions and replacements without replaying equal values. */
    protected val onNewJob = parentRepo.onNewValue.onEach {
        refresh(key = it.first)
    }.launchIn(scope = scope)

    /** A later addition can already have restored a removed value. */
    protected val onRemoveJob = parentRepo.onValueRemoved.onEach {
        refresh(key = it.first)
    }.launchIn(scope = scope)

    /** A replacement can clear a key before publishing its new values. */
    private val onDataClearedJob = parentRepo.onDataCleared.onEach {
        refresh(key = it)
    }.launchIn(scope = scope)

    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        locker.withWriteLock {
            kvCache.clear()
        }
    }
}

/** Create a write cache without guaranteed reconciliation of external writes. */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use DirectFullKeyValuesCacheRepo with a KeyValuesRepo.")
fun <Key, Value> WriteKeyValuesRepo<Key, Value>.directlyCached(
    kvCache: KeyValueRepo<Key, List<Value>>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
) = DirectFullWriteKeyValuesCacheRepo(this, kvCache, scope, locker)

/**
 * Refresh changed keys from [kvsRepo] while [scope] is active. External writes become visible
 * after notification processing, even when [skipStartInvalidate] disables the initial snapshot.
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

    /** Clear entire matching keys, repeating the current page as keys are removed. */
    override suspend fun clearWithValue(v: Value) {
        doAllWithCurrentPaging {
            kvsRepo.keys(
                v = v,
                pagination = it,
            ).also { page ->
                page.results.forEach {
                    clear(k = it)
                }
            }
        }
    }

    /** Reload the cache after removing [v] so retained siblings and empty keys match the source. */
    override suspend fun removeWithValue(v: Value) {
        locker.withWriteLock {
            kvsRepo.removeWithValue(v = v)
            kvCache.actualizeAll(parentRepo = kvsRepo)
        }
    }

    protected open suspend fun initialInvalidate() {
        try {
            kvCache.actualizeAll(parentRepo, locker = null)
        } finally {
            locker.unlockWrite()
        }
    }

    /** Serialize a full reload with key refreshes so an older snapshot cannot overwrite a newer notification. */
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

    /** Replace cached lists with the complete stored lists, including repeated values. */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        locker.withWriteLock {
            kvsRepo.set(toSet = toSet)
            refreshKeys(keys = toSet.keys)
        }
    }

    /** Preserve source order and membership for repeated additions and duplicates in a single batch. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        locker.withWriteLock {
            kvsRepo.add(toAdd = toAdd)
            refreshKeys(keys = toAdd.keys)
        }
    }

    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        locker.withWriteLock {
            kvsRepo.remove(toRemove)
            toRemove.forEach {
                val filtered = it.value.filter { v ->
                    !parentRepo.contains(it.key, v)
                }.ifEmpty {
                    return@forEach
                }.toSet()
                val resultList = (kvCache.get(it.key) ?: emptyList()) - filtered
                if (resultList.isEmpty()) {
                    kvCache.unset(it.key)
                } else {
                    kvCache.set(
                        it.key,
                        resultList
                    )
                }
            }
        }
    }

    override suspend fun clear(k: Key) {
        locker.withWriteLock {
            kvsRepo.clear(k)
            if (parentRepo.contains(k)) {
                return@withWriteLock
            }
            kvCache.unset(k)
        }
    }
}

fun <Key, Value> KeyValuesRepo<Key, Value>.directlyFullyCached(
    kvCache: KeyValueRepo<Key, List<Value>> = MapKeyValueRepo(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(),
) = DirectFullKeyValuesCacheRepo(this, kvCache, scope, skipStartInvalidate, locker)
