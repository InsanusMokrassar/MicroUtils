package dev.inmo.micro_utils.repos.cache.full.direct

import dev.inmo.micro_utils.common.Warning
import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.launchLoggingDropExceptions
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.*
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Serves all object and ID queries directly from [kvCache] under a read permit. This reader
 * performs no automatic load. Call [invalidate] before reading from an initially empty cache.
 *
 * @param parentRepo Supplies complete snapshots when a refresh is requested.
 * @param kvCache Storage for all objects, keyed by ID. Its key order determines page order.
 * @param locker Coordinates reads and snapshot replacement.
 * @param idGetter Extracts the stored ID for subclasses that mirror object changes.
 */
open class DirectFullReadCRUDCacheRepo<ObjectType, IdType>(
    protected val parentRepo: ReadCRUDRepo<ObjectType, IdType>,
    protected val kvCache: KeyValueRepo<IdType, ObjectType>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
    protected val idGetter: (ObjectType) -> IdType
) : ReadCRUDRepo<ObjectType, IdType>, DirectFullCacheRepo {
    /** Load the source map before taking the write lock to clear and repopulate the cache. */
    protected open suspend fun actualizeAll() {
        kvCache.actualizeAll(parentRepo, locker = locker)
    }

    /** Read a page of cached objects in the cache's value order. */
    override suspend fun getByPagination(pagination: Pagination): PaginationResult<ObjectType> = locker.withReadAcquire {
        kvCache.values(pagination)
    }

    /** Use the corresponding page of cache keys as object IDs. */
    override suspend fun getIdsByPagination(pagination: Pagination): PaginationResult<IdType> = locker.withReadAcquire {
        kvCache.keys(pagination)
    }

    /** Count locally stored IDs, including when the initial snapshot is still absent. */
    override suspend fun count(): Long = locker.withReadAcquire {
        kvCache.count()
    }

    /** Check whether [id] exists in the current local snapshot. */
    override suspend fun contains(id: IdType): Boolean = locker.withReadAcquire {
        kvCache.contains(id)
    }

    /** Return the cached ID-to-object map under a read permit. */
    override suspend fun getAll(): Map<IdType, ObjectType> = locker.withReadAcquire {
        kvCache.getAll()
    }

    /** Look up [id] locally and return null on a miss without loading from the source. */
    override suspend fun getById(id: IdType): ObjectType? = locker.withReadAcquire {
        kvCache.get(id)
    }

    /** Refresh all records from [parentRepo], retaining the previous cache if the source read fails. */
    override suspend fun invalidate() {
        actualizeAll()
    }
}

/** Read solely from [kvCache]. Use [DirectFullReadCRUDCacheRepo.invalidate] to populate or refresh it. */
fun <ObjectType, IdType> ReadCRUDRepo<ObjectType, IdType>.directlyCached(
    kvCache: KeyValueRepo<IdType, ObjectType>,
    locker: SmartRWLocker = SmartRWLocker(),
    idGetter: (ObjectType) -> IdType
) = DirectFullReadCRUDCacheRepo(this, kvCache, locker, idGetter)

/**
 * Reads the cached map directly and shares it with [WriteCRUDCacheRepo], which mirrors write
 * results and source events. Startup schedules a snapshot load unless explicitly skipped.
 * A failed startup load is logged, and reads then see the available cache contents.
 *
 * @param crudRepo Source of snapshots, write results and change events.
 * @param cache Shares the current revision across direct writes, refreshes and source events.
 * @param scope Owns the initial refresh and source change subscriptions.
 * @param skipStartInvalidate Use the supplied cache as it stands, without an initial fetch.
 * @param locker Coordinates cache access. Its constructor default blocks reads during startup loading.
 * @param idGetter Extracts the storage ID from each created or updated object.
 */
open class DirectFullCRUDCacheRepo<ObjectType, IdType, InputValueType>(
    protected val crudRepo: CRUDRepo<ObjectType, IdType, InputValueType>,
    cache: RevisionedCache<IdType, ObjectType>,
    scope: CoroutineScope,
    skipStartInvalidate: Boolean,
    locker: SmartRWLocker,
    idGetter: (ObjectType) -> IdType,
) : DirectFullReadCRUDCacheRepo<ObjectType, IdType>(
    parentRepo = crudRepo,
    kvCache = cache,
    locker = locker,
    idGetter = idGetter,
),
    WriteCRUDRepo<ObjectType, IdType, InputValueType> by WriteCRUDCacheRepo(
        parentRepo = crudRepo,
        kvCache = cache,
        scope = scope,
        locker = locker,
        idGetter = idGetter,
    ),
    CRUDRepo<ObjectType, IdType, InputValueType> {
    /** Share [kvCache] between both delegates, including protected writes by subclasses. */
    constructor(
        crudRepo: CRUDRepo<ObjectType, IdType, InputValueType>,
        kvCache: KeyValueRepo<IdType, ObjectType>,
        scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
        skipStartInvalidate: Boolean = false,
        locker: SmartRWLocker = SmartRWLocker(writeIsLocked = !skipStartInvalidate),
        idGetter: (ObjectType) -> IdType,
    ) : this(
        crudRepo = crudRepo,
        cache = RevisionedCache(storage = kvCache),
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
            kvCache.actualizeAll(parentRepo, locker = null)
        } finally {
            locker.unlockWrite()
        }
    }

    /** Replace the local map with a newly loaded source snapshot. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}

/**
 * Create a [DirectFullCRUDCacheRepo] that reads solely from [kvCache]. The factory's default
 * [locker] permits reads before the asynchronous initial load finishes. Supply a populated
 * cache when [skipStartInvalidate] is set and existing records must be visible immediately.
 */
fun <ObjectType, IdType, InputType> CRUDRepo<ObjectType, IdType, InputType>.directFullyCached(
    kvCache: KeyValueRepo<IdType, ObjectType> = MapKeyValueRepo(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    skipStartInvalidate: Boolean = false,
    locker: SmartRWLocker = SmartRWLocker(),
    idGetter: (ObjectType) -> IdType
) = DirectFullCRUDCacheRepo(this, kvCache, scope, skipStartInvalidate, locker, idGetter)
