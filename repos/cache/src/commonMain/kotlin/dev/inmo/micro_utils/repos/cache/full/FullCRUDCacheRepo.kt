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
import dev.inmo.micro_utils.repos.cache.*
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Caches individual records immediately. ID and object pages both use the cache's order
 * after loading the first complete snapshot. Counts use the source until then.
 *
 * @param parentRepo Supplies missing records and complete snapshots.
 * @param snapshot Shared with the write delegate to track changes during source reads.
 * @param locker Protects cached entries and snapshot installation.
 * @param idGetter Extracts the stored ID from an object returned by the source.
 */
open class FullReadCRUDCacheRepo<ObjectType, IdType> internal constructor(
    protected val parentRepo: ReadCRUDRepo<ObjectType, IdType>,
    private val snapshot: FullCacheSnapshot<IdType, ObjectType>,
    protected val locker: SmartRWLocker,
    protected val idGetter: (ObjectType) -> IdType,
) : ReadCRUDRepo<ObjectType, IdType>, FullCacheRepo {
    /** Store records by ID in [kvCache], which must retain every entry between refreshes. */
    constructor(
        parentRepo: ReadCRUDRepo<ObjectType, IdType>,
        kvCache: KeyValueRepo<IdType, ObjectType>,
        locker: SmartRWLocker = SmartRWLocker(),
        idGetter: (ObjectType) -> IdType,
    ) : this(
        parentRepo = parentRepo,
        snapshot = FullCacheSnapshot(
            storage = kvCache,
            locker = locker,
            load = {
                parentRepo.getAll()
            },
        ),
        locker = locker,
        idGetter = idGetter,
    )

    /** Track cache mutations under the lock shared with the writer. */
    protected val kvCache: KeyValueRepo<IdType, ObjectType> = snapshot

    /**
     * Try [action] under a read permit. When it returns an absent result, release the permit,
     * run [actionElse] against the source and pass its result to [actualize] for caching.
     *
     * @return The first present cache result or the source result after the refresh completes.
     */
    protected suspend inline fun <T> doOrTakeAndActualize(
        action: KeyValueRepo<IdType, ObjectType>.() -> Optional<T>,
        actionElse: ReadCRUDRepo<ObjectType, IdType>.() -> T,
        actualize: KeyValueRepo<IdType, ObjectType>.(T) -> Unit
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
        action: KeyValueRepo<IdType, ObjectType>.() -> Optional<T>,
        actionElse: ReadCRUDRepo<ObjectType, IdType>.() -> T,
        actualize: KeyValueRepo<IdType, ObjectType>.(T) -> Unit
    ): T = doOrTakeAndActualize(
        action = action,
        actionElse = actionElse,
        actualize = { locker.withWriteLock { actualize(it) } }
    )

    /** Reload the map without replacing newer objects with an earlier snapshot. */
    protected open suspend fun actualizeAll() {
        snapshot.refresh()
    }

    /** Select objects in the cache's ID order even when this call first populates the cache. */
    override suspend fun getByPagination(pagination: Pagination): PaginationResult<ObjectType> = snapshot.read {
        values(pagination = pagination)
    }

    /** Page the same sequence of IDs as [getByPagination]. */
    override suspend fun getIdsByPagination(pagination: Pagination): PaginationResult<IdType> = snapshot.read {
        keys(pagination = pagination)
    }

    /** Use the source count until a complete snapshot is available, then count cached IDs. */
    override suspend fun count(): Long = locker.withReadAcquire {
        if (snapshot.loaded) kvCache.count() else parentRepo.count()
    }

    /** Check the source on a local miss and load the matching object when the ID is present. */
    override suspend fun contains(id: IdType): Boolean = doOrTakeAndActualizeWithWriteLock(
        { contains(id).takeIf { it }.optionalOrAbsentIfNull },
        { contains(id) },
        { if (it) parentRepo.getById(id) ?.let { kvCache.set(id, it) } }
    )

    /** Read all IDs from a complete snapshot, loading one on demand. */
    override suspend fun getAll(): Map<IdType, ObjectType> = snapshot.read {
        getAll()
    }

    /** Use a cached object or load it from the source and cache it under the ID returned by [idGetter]. */
    override suspend fun getById(id: IdType): ObjectType? = doOrTakeAndActualizeWithWriteLock(
        { get(id) ?.optional ?: Optional.absent() },
        { getById(id) },
        { it ?.let { kvCache.set(idGetter(it), it) } }
    )

    /** Replace the cache from the source and enable local counts and pagination. */
    override suspend fun invalidate() {
        actualizeAll()
    }
}

/** Create a [FullReadCRUDCacheRepo] that loads its snapshot on demand into [kvCache]. */
fun <ObjectType, IdType> ReadCRUDRepo<ObjectType, IdType>.cached(
    kvCache: KeyValueRepo<IdType, ObjectType>,
    locker: SmartRWLocker = SmartRWLocker(),
    idGetter: (ObjectType) -> IdType
) = FullReadCRUDCacheRepo(this, kvCache, locker, idGetter)

/**
 * Combines [FullReadCRUDCacheRepo] with [WriteCRUDCacheRepo] so writes update cached objects
 * directly and through source notifications. Unless skipped, the initial refresh runs in the
 * background. When it starts with the write lock held it seeds individual records without
 * marking the snapshot complete for collection queries.
 *
 * @param crudRepo Source for snapshots, writes and object change events.
 * @param snapshot Tracks the read and write delegates' changes under the same lock.
 * @param scope Owns the initial refresh and subscriptions to source changes.
 * @param skipStartInvalidate Skip the initial refresh and keep the existing cache contents.
 * @param locker Shared lock. The constructor default blocks readers during the initial refresh.
 * @param idGetter Extracts the ID assigned to each stored record.
 */
open class FullCRUDCacheRepo<ObjectType, IdType, InputValueType> private constructor(
    protected val crudRepo: CRUDRepo<ObjectType, IdType, InputValueType>,
    snapshot: FullCacheSnapshot<IdType, ObjectType>,
    scope: CoroutineScope,
    skipStartInvalidate: Boolean,
    locker: SmartRWLocker,
    idGetter: (ObjectType) -> IdType,
) : FullReadCRUDCacheRepo<ObjectType, IdType>(
    parentRepo = crudRepo,
    snapshot = snapshot,
    locker = locker,
    idGetter = idGetter,
),
    WriteCRUDRepo<ObjectType, IdType, InputValueType> by WriteCRUDCacheRepo(
        parentRepo = crudRepo,
        kvCache = snapshot,
        scope = scope,
        locker = locker,
        idGetter = idGetter,
    ),
    CRUDRepo<ObjectType, IdType, InputValueType> {
    /** Share [kvCache] and the pending load revision across both delegates and all event collectors. */
    constructor(
        crudRepo: CRUDRepo<ObjectType, IdType, InputValueType>,
        kvCache: KeyValueRepo<IdType, ObjectType>,
        scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
        skipStartInvalidate: Boolean = false,
        locker: SmartRWLocker = SmartRWLocker(writeIsLocked = !skipStartInvalidate),
        idGetter: (ObjectType) -> IdType,
    ) : this(
        crudRepo = crudRepo,
        snapshot = FullCacheSnapshot(
            storage = kvCache,
            locker = locker,
            load = {
                crudRepo.getAll()
            },
        ),
        scope = scope,
        skipStartInvalidate = skipStartInvalidate,
        locker = locker,
        idGetter = idGetter,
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

    /**
     * Load all source entries with the startup write lock already held. Release it in `finally`
     * so a failed load also lets waiting readers and writers proceed.
     */
    protected open suspend fun initialInvalidate() {
        try {
            kvCache.actualizeAll(crudRepo, locker = null)
        } finally {
            locker.unlockWrite()
        }
    }
    /** Reload all records and enable local collection queries under the shared lock. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}

/**
 * Create a [FullCRUDCacheRepo] and schedule a refresh in [scope] unless [skipStartInvalidate]
 * is set. The factory's default [locker] allows reads while the snapshot is loading.
 */
fun <ObjectType, IdType, InputType> CRUDRepo<ObjectType, IdType, InputType>.fullyCached(
    kvCache: KeyValueRepo<IdType, ObjectType> = MapKeyValueRepo(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(),
    idGetter: (ObjectType) -> IdType
) = FullCRUDCacheRepo(this, kvCache, scope, skipStartInvalidate, locker, idGetter)

/** Forward to [fullyCached] with the same storage, refresh options and ID extractor. */
@Deprecated("Renamed", ReplaceWith("this.fullyCached(kvCache, scope, idGetter)", "dev.inmo.micro_utils.repos.cache.full.fullyCached"))
fun <ObjectType, IdType, InputType> CRUDRepo<ObjectType, IdType, InputType>.cached(
    kvCache: KeyValueRepo<IdType, ObjectType>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(),
    idGetter: (ObjectType) -> IdType
) = fullyCached(kvCache, scope, skipStartInvalidate, locker, idGetter)
