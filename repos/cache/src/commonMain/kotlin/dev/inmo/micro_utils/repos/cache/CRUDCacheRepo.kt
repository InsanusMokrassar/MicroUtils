package dev.inmo.micro_utils.repos.cache

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.cache.KVCache
import dev.inmo.micro_utils.repos.cache.util.ActualizeAllClearMode
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import dev.inmo.micro_utils.repos.cache.util.applyCacheBatch
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import dev.inmo.micro_utils.repos.cache.util.refreshCacheBatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.yield

/**
 * Caches records by ID on demand. The source handles pagination and counts even when some records
 * are already cached. This reader does not subscribe to source changes.
 *
 * @param parentRepo Source for missing records and collection queries.
 * @param kvCache Local records indexed by ID. Entries may be evicted.
 * @param locker Coordinates cache access with writers sharing this cache.
 * @param idGetter Extracts the storage ID from a record for subclasses that mirror writes.
 */
open class ReadCRUDCacheRepo<ObjectType, IdType>(
    protected val parentRepo: ReadCRUDRepo<ObjectType, IdType>,
    protected val kvCache: KVCache<IdType, ObjectType>,
    protected val locker: SmartRWLocker = SmartRWLocker(),
    protected val idGetter: (ObjectType) -> IdType
) : ReadCRUDRepo<ObjectType, IdType> by parentRepo, CommonCacheRepo {
    /** Look up [id] locally, releasing the read permit before fetching and storing a missing record. */
    override suspend fun getById(id: IdType): ObjectType? = locker.withReadAcquire {
        kvCache.get(id)
    } ?: (parentRepo.getById(id) ?.also {
        locker.withWriteLock {
            kvCache.set(id, it)
        }
    })

    /**
     * Use the cached map when its size equals the source count. Otherwise return the entire source
     * map and replace the cache from it, subject to eviction. Equal counts alone cannot detect
     * replacements in the source.
     */
    override suspend fun getAll(): Map<IdType, ObjectType> {
        return locker.withReadAcquire {
            kvCache.getAll()
        }.takeIf { it.size.toLong() == count() } ?: parentRepo.getAll().also {
            locker.withWriteLock {
                kvCache.actualizeAll(clearMode = ActualizeAllClearMode.BeforeSet) { it }
            }
        }
    }

    /** Accept a cached ID immediately and check the source on a miss without loading the object. */
    override suspend fun contains(id: IdType): Boolean = locker.withReadAcquire {
        kvCache.contains(id)
    } || parentRepo.contains(id)

    /** Discard cached records under the write lock. Later lookups reload them individually. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() = locker.withWriteLock {
        kvCache.clear()
    }
}

/** Use [kvCache] for individual ID lookups and keep page queries on this repository. */
fun <ObjectType, IdType> ReadCRUDRepo<ObjectType, IdType>.cached(
    kvCache: KVCache<IdType, ObjectType>,
    locker: SmartRWLocker = SmartRWLocker(),
    idGetter: (ObjectType) -> IdType
) = ReadCRUDCacheRepo(this, kvCache, locker, idGetter)

/**
 * Forwards mutations to the source and updates cached records from the returned objects and IDs.
 * Also collects the source's change flows so changes made elsewhere can reach the same cache.
 * The cache is updated after the source operation and a cache failure cannot roll it back.
 *
 * @param parentRepo Executes writes and publishes object changes.
 * @param kvCache Receives records keyed by their stored IDs.
 * @param scope Owns the three change subscriptions. Cancelling it stops background updates.
 * @param locker Serializes cache mutations with other users of the same lock.
 * @param idGetter Extracts the ID assigned to each stored object.
 */
open class WriteCRUDCacheRepo<ObjectType, IdType, InputValueType>(
    protected val parentRepo: WriteCRUDRepo<ObjectType, IdType, InputValueType>,
    kvCache: KeyValueRepo<IdType, ObjectType>,
    protected val scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    protected val locker: SmartRWLocker = SmartRWLocker(),
    protected val idGetter: (ObjectType) -> IdType
) : WriteCRUDRepo<ObjectType, IdType, InputValueType>, CommonCacheRepo {
    /** Share the revision with full snapshots and direct writes from the read delegate. */
    private val trackedCache = kvCache as? RevisionedCache<IdType, ObjectType> ?: RevisionedCache(storage = kvCache)

    /** Subclass writes under [locker] must also invalidate pending reads. */
    protected val kvCache: KeyValueRepo<IdType, ObjectType> = trackedCache

    /** Created records as published by the source, independent of cache update completion. */
    override val newObjectsFlow: Flow<ObjectType> by parentRepo::newObjectsFlow
    /** Updated records from the source, forwarded without a second cache event. */
    override val updatedObjectsFlow: Flow<ObjectType> by parentRepo::updatedObjectsFlow
    /** IDs reported as deleted by the source. */
    override val deletedObjectsIdsFlow: Flow<IdType> by parentRepo::deletedObjectsIdsFlow

    /**
     * Read the source without the cache lock. If a write overtakes the lookup, retry the batch
     * so unrelated IDs are still delivered even when no further notifications arrive.
     */
    private suspend fun refresh(
        ids: List<IdType>,
        read: suspend (IdType) -> ObjectType?,
    ) {
        while (true) {
            val before = locker.withReadAcquire {
                trackedCache.revision
            }
            var retry = false
            refreshCacheBatch(
                keys = ids,
                background = true,
                read = read,
            ) { toSet, toUnset ->
                locker.withWriteLock {
                    if (before == trackedCache.revision) {
                        trackedCache.applyCacheBatch(
                            toSet = toSet,
                            toUnset = toUnset,
                        )
                    } else {
                        retry = true
                    }
                }
            }
            if (!retry) return
            yield()
        }
    }

    /** Resolve readable sources by ID. Write-only sources supply the batch contents directly. */
    private val subscriptions = parentRepo.observeKeyChanges(
        scope = scope,
        idGetter = idGetter,
        refresh = ::refresh,
        update = { toSet, toUnset ->
            locker.withWriteLock {
                trackedCache.applyCacheBatch(
                    toSet = toSet,
                    toUnset = toUnset,
                )
            }
        },
    )

    /** Subscription to creations, including recreation of an earlier ID. */
    val createdObjectsFlowJob = subscriptions[0]

    /** Subscription to updates of existing records. */
    val updatedObjectsFlowJob = subscriptions[1]

    /** Subscription to deletions, including IDs subsequently reused. */
    val deletedObjectsFlowJob = subscriptions[2]

    /** Evict all requested IDs after the source deletion completes. */
    override suspend fun deleteById(ids: List<IdType>) = parentRepo.deleteById(ids).also {
        locker.withWriteLock {
            kvCache.unset(ids)
        }
    }

    /**
     * Evict every requested ID, then store the records returned by the source under their resulting
     * IDs. The returned list can omit records the source could not update.
     */
    override suspend fun update(values: List<UpdatedValuePair<IdType, InputValueType>>): List<ObjectType> {
        val updated = parentRepo.update(values)

        locker.withWriteLock {
            kvCache.unset(values.map { it.id })
            kvCache.set(updated.associateBy { idGetter(it) })
        }

        return updated
    }

    /**
     * On a successful update, remove the old ID and cache the returned object under its current ID.
     * A null result leaves the cache unchanged.
     */
    override suspend fun update(id: IdType, value: InputValueType): ObjectType? {
        return parentRepo.update(id, value) ?.also {
            locker.withWriteLock {
                kvCache.unset(id)
                kvCache.set(idGetter(it), it)
            }
        }
    }

    /** Cache the created records by their assigned IDs and return the source list in its original order. */
    override suspend fun create(values: List<InputValueType>): List<ObjectType> {
        val created = parentRepo.create(values)

        locker.withWriteLock {
            kvCache.set(
                created.associateBy { idGetter(it) }
            )
        }

        return created
    }

    /** Clear the local records while keeping the change subscriptions active. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() = locker.withWriteLock {
        kvCache.clear()
    }
}

/** Mirror writes and collect changes in [scope] using [idGetter] to index returned records in [kvCache]. */
fun <ObjectType, IdType, InputType> WriteCRUDRepo<ObjectType, IdType, InputType>.caching(
    kvCache: KVCache<IdType, ObjectType>,
    scope: CoroutineScope,
    locker: SmartRWLocker = SmartRWLocker(),
    idGetter: (ObjectType) -> IdType
) = WriteCRUDCacheRepo(this, kvCache, scope, locker, idGetter)


/**
 * Combines [ReadCRUDCacheRepo] and [WriteCRUDCacheRepo] with shared storage and locking.
 * Reads populate individual entries and writes update them both directly and through source events.
 *
 * @param crudRepo Source for reads, writes and change notifications.
 * @param kvCache Record storage, which may evict older entries.
 * @param scope Owns the write delegate's change subscriptions.
 * @param locker Coordinates reads, write results and event handling.
 * @param idGetter Extracts the stored ID from a created or updated record.
 */
open class CRUDCacheRepo<ObjectType, IdType, InputValueType>(
    protected val crudRepo: CRUDRepo<ObjectType, IdType, InputValueType>,
    kvCache: KVCache<IdType, ObjectType>,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    locker: SmartRWLocker = SmartRWLocker(),
    idGetter: (ObjectType) -> IdType
) : ReadCRUDCacheRepo<ObjectType, IdType>(
    crudRepo,
    kvCache,
    locker,
    idGetter
),
WriteCRUDRepo<ObjectType, IdType, InputValueType> by WriteCRUDCacheRepo(
    crudRepo,
    kvCache,
    scope,
    locker,
    idGetter
),
CRUDRepo<ObjectType, IdType, InputValueType> {
    /** Fetch the full source map before replacing local records under the write lock. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() = kvCache.actualizeAll(parentRepo, locker = locker)
}

/** Share [kvCache] and [locker] between on-demand reads and writes observed in [scope]. */
fun <ObjectType, IdType, InputType> CRUDRepo<ObjectType, IdType, InputType>.cached(
    kvCache: KVCache<IdType, ObjectType>,
    scope: CoroutineScope,
    locker: SmartRWLocker = SmartRWLocker(),
    idGetter: (ObjectType) -> IdType
) = CRUDCacheRepo(this, kvCache, scope, locker, idGetter)
