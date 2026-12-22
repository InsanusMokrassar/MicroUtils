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

open class FullReadKeyValueCacheRepo<Key,Value>(
    protected val parentRepo: ReadKeyValueRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, Value>,
    protected val locker: SmartRWLocker = SmartRWLocker()
) : ReadKeyValueRepo<Key, Value>, FullCacheRepo {
    /** Guarded by [locker]. Single-key reads can populate the cache before a full snapshot arrives. */
    private var snapshotLoaded = false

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
    protected suspend inline fun <T> doOrTakeAndActualizeWithWriteLock(
        action: KeyValueRepo<Key, Value>.() -> Optional<T>,
        actionElse: ReadKeyValueRepo<Key, Value>.() -> T,
        actualize: KeyValueRepo<Key, Value>.(T) -> Unit
    ): T = doOrTakeAndActualize(
        action = action,
        actionElse = actionElse,
        actualize = { locker.withWriteLock { actualize(it) } }
    )

    /** Publish the completeness flag together with the replacement data under the write lock. */
    protected open suspend fun actualizeAll() {
        val snapshot = parentRepo.getAll()
        locker.withWriteLock {
            kvCache.actualizeAll {
                snapshot
            }
            snapshotLoaded = true
        }
    }

    override suspend fun get(k: Key): Value? = doOrTakeAndActualizeWithWriteLock(
        { get(k) ?.optional ?: Optional.absent() },
        { get(k) },
        { kvCache.set(k, it ?: return@doOrTakeAndActualizeWithWriteLock) }
    )

    /** Read a complete page from the source until a full snapshot is available. */
    override suspend fun values(
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Value> = doOrTakeAndActualize(
        action = {
            if (snapshotLoaded) {
                values(
                    pagination = pagination,
                    reversed = reversed,
                ).optional
            } else {
                Optional.absent()
            }
        },
        actionElse = {
            values(
                pagination = pagination,
                reversed = reversed,
            )
        },
        actualize = {
            if (it.results.isNotEmpty()) actualizeAll()
        },
    )

    /** Count source records until a complete snapshot has populated the cache. */
    override suspend fun count(): Long = locker.withReadAcquire {
        if (snapshotLoaded) kvCache.count() else parentRepo.count()
    }

    override suspend fun contains(key: Key): Boolean = doOrTakeAndActualizeWithWriteLock(
        { contains(key).takeIf { it }.optionalOrAbsentIfNull },
        { contains(key) },
        { if (it) parentRepo.get(key) ?.also { kvCache.set(key, it) } }
    )

    /** Replace any partially cached records on the first full read, including an empty snapshot. */
    override suspend fun getAll(): Map<Key, Value> = doOrTakeAndActualizeWithWriteLock(
        action = {
            if (snapshotLoaded) getAll().optional else Optional.absent()
        },
        actionElse = {
            getAll()
        },
        actualize = { snapshot ->
            kvCache.actualizeAll(clearMode = ActualizeAllClearMode.BeforeSet) {
                snapshot
            }
            snapshotLoaded = true
        },
    )

    /** Read a complete page from the source until a full snapshot is available. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Key> = doOrTakeAndActualize(
        action = {
            if (snapshotLoaded) {
                keys(
                    pagination = pagination,
                    reversed = reversed,
                ).optional
            } else {
                Optional.absent()
            }
        },
        actionElse = {
            keys(
                pagination = pagination,
                reversed = reversed,
            )
        },
        actualize = {
            if (it.results.isNotEmpty()) actualizeAll()
        },
    )

    /** Read a complete page from the source until a full snapshot is available. */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<Key> = doOrTakeAndActualize(
        action = {
            if (snapshotLoaded) {
                keys(
                    v = v,
                    pagination = pagination,
                    reversed = reversed,
                ).optional
            } else {
                Optional.absent()
            }
        },
        actionElse = {
            keys(
                v = v,
                pagination = pagination,
                reversed = reversed,
            )
        },
        actualize = {
            if (it.results.isNotEmpty()) actualizeAll()
        },
    )

    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}

fun <Key, Value> ReadKeyValueRepo<Key, Value>.cached(
    kvCache: KeyValueRepo<Key, Value>,
    locker: SmartRWLocker = SmartRWLocker()
) = FullReadKeyValueCacheRepo(this, kvCache, locker)

open class FullWriteKeyValueCacheRepo<Key,Value>(
    parentRepo: WriteKeyValueRepo<Key, Value>,
    protected val kvCache: KeyValueRepo<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    protected val locker: SmartRWLocker = SmartRWLocker()
) : WriteKeyValueRepo<Key, Value> by parentRepo, FullCacheRepo {
    protected val onNewJob = parentRepo.onNewValue.onEach {
        locker.withWriteLock {
            kvCache.set(it.first, it.second)
        }
    }.launchIn(scope)
    protected val onRemoveJob = parentRepo.onValueRemoved.onEach {
        locker.withWriteLock {
            kvCache.unset(it)
        }
    }.launchIn(scope)

    override suspend fun invalidate() {
        locker.withWriteLock {
            kvCache.clear()
        }
    }
}

fun <Key, Value> WriteKeyValueRepo<Key, Value>.caching(
    kvCache: KeyValueRepo<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default)
) = FullWriteKeyValueCacheRepo(this, kvCache, scope)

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

    /** Remove matching entries from the source and cache before allowing another read. */
    override suspend fun unsetWithValues(toUnset: List<Value>) {
        locker.withWriteLock {
            kvRepo.unsetWithValues(toUnset = toUnset)
            kvCache.unsetWithValues(toUnset = toUnset)
        }
    }

    protected open suspend fun initialInvalidate() {
        try {
            kvCache.actualizeAll(parentRepo, locker = null)
        } finally {
            locker.unlockWrite()
        }
    }
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        kvCache.actualizeAll(parentRepo, locker)
    }

    override suspend fun clear() {
        kvRepo.clear()
        kvCache.clear()
    }

    override suspend fun set(toSet: Map<Key, Value>) {
        locker.withWriteLock {
            kvRepo.set(toSet)
            kvCache.set(
                toSet.filter {
                    parentRepo.contains(it.key)
                }
            )
        }
    }

    override suspend fun unset(toUnset: List<Key>) {
        locker.withWriteLock {
            kvRepo.unset(toUnset)
            kvCache.unset(
                toUnset.filter {
                    !parentRepo.contains(it)
                }
            )
        }
    }
}

fun <Key, Value> KeyValueRepo<Key, Value>.fullyCached(
    kvCache: KeyValueRepo<Key, Value> = MapKeyValueRepo(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker()
) = FullKeyValueCacheRepo(this, kvCache, scope, skipStartInvalidate, locker)

@Deprecated("Renamed", ReplaceWith("this.fullyCached(kvCache, scope)", "dev.inmo.micro_utils.repos.cache.full.fullyCached"))
fun <Key, Value> KeyValueRepo<Key, Value>.cached(
    kvCache: KeyValueRepo<Key, Value>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker()
) = fullyCached(kvCache, scope, skipStartInvalidate, locker)
