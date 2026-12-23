package dev.inmo.micro_utils.repos.cache.fallback.crud

import dev.inmo.micro_utils.coroutines.runCatchingSafely
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.FallbackCacheRepo
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import dev.inmo.micro_utils.repos.cache.fallback.FallbackStorage
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Tries each read against the source and answers failed calls from a local ID-to-record map.
 * Successful object reads update the map. Periodic full refreshes replace it, so the fallback
 * may be incomplete before the first successful load or stale after a failed refresh.
 *
 * @param originalRepo Supplies records, ID pages and counts.
 * @param scope Owns the periodic refresh job.
 * @param fallback Stores the fallback records by ID, in memory by default.
 * @param recacheDelay Milliseconds to wait after each background refresh attempt.
 * @param actionWrapper Controls source reads requested by callers. Background refreshes bypass it.
 * @param idGetter Extracts the stored ID from a record returned by a lookup or page.
 */
open class AutoRecacheReadCRUDRepo<RegisteredObject, Id> internal constructor(
    protected val originalRepo: ReadCRUDRepo<RegisteredObject, Id>,
    protected val scope: CoroutineScope,
    internal val fallback: FallbackStorage<Id, RegisteredObject>,
    protected val recacheDelay: Long,
    protected val actionWrapper: ActionWrapper,
    protected val idGetter: (RegisteredObject) -> Id,
) : ReadCRUDRepo<RegisteredObject, Id>, FallbackCacheRepo {
    /** Coordinate foreground calls and background jobs using a private fallback lock. */
    constructor(
        originalRepo: ReadCRUDRepo<RegisteredObject, Id>,
        scope: CoroutineScope,
        kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds,
        actionWrapper: ActionWrapper = ActionWrapper.Direct,
        idGetter: (RegisteredObject) -> Id,
    ) : this(
        originalRepo = originalRepo,
        scope = scope,
        fallback = FallbackStorage(storage = kvCache),
        recacheDelay = recacheDelay,
        actionWrapper = actionWrapper,
        idGetter = idGetter,
    )

    /** Original storage for subclasses. Direct access bypasses the fallback lock. */
    protected val kvCache: KeyValueRepo<Id, RegisteredObject> = fallback.storage

    /**
     * Starts a refresh immediately and waits [recacheDelay] after each attempt. Cancel this job to
     * stop periodic refreshes while keeping on-demand reads available.
     */
    val autoUpdateJob = scope.launch {
        while (isActive) {
            actualizeAll()

            delay(recacheDelay)
        }
    }

    /**
     * Apply [ActionWrapper.Timeouted] to foreground source reads. The refresh loop uses its own schedule.
     *
     * @param originalRepo Supplies records, ID pages and counts.
     * @param scope Owns the periodic refresh job.
     * @param originalCallTimeoutMillis Time limit in milliseconds for each wrapped source read.
     * @param kvCache Stores the fallback records by ID, in memory by default.
     * @param recacheDelay Milliseconds to wait after each background refresh attempt.
     * @param idGetter Extracts the stored ID from a record returned by a lookup or page.
     */
    constructor(
        originalRepo: ReadCRUDRepo<RegisteredObject, Id>,
        scope: CoroutineScope,
        originalCallTimeoutMillis: Long,
        kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds,
        idGetter: (RegisteredObject) -> Id
    ) : this(originalRepo, scope, kvCache, recacheDelay, ActionWrapper.Timeouted(originalCallTimeoutMillis), idGetter)

    /**
     * Read the source outside the cache lock, then replace all entries under one write lock.
     * This refresh bypasses [actionWrapper].
     *
     * @return A failed result if loading or replacing the snapshot fails.
     */
    protected open suspend fun actualizeAll(): Result<Unit> {
        return runCatchingSafely {
            fallback.replace(snapshot = originalRepo.getAll())
        }
    }

    /** Use source membership when available and consult cached IDs only if that call fails. */
    override suspend fun contains(id: Id): Boolean = actionWrapper.wrap {
        originalRepo.contains(id)
    }.getOrElse {
        fallback.read(key = id) {
            kvCache.contains(key = id)
        }
    }

    /**
     * Replace the cached map after a successful source read, including an empty result.
     * Return the current cached map if the source call fails.
     */
    override suspend fun getAll(): Map<Id, RegisteredObject> = actionWrapper.wrap {
        originalRepo.getAll()
    }.onSuccess {
        fallback.replace(snapshot = it)
    }.getOrElse {
        fallback.read {
            kvCache.getAll()
        }
    }

    /** Return the source count or, on failure, the number of cached IDs. */
    override suspend fun count(): Long = actionWrapper.wrap {
        originalRepo.count()
    }.getOrElse {
        fallback.read {
            kvCache.count()
        }
    }

    /** Cache every record on a successful source page. On failure, page the local records in cache order. */
    override suspend fun getByPagination(
        pagination: Pagination
    ): PaginationResult<RegisteredObject> = actionWrapper.wrap {
        originalRepo.getByPagination(pagination)
    }.getOrNull() ?.also {
        it.results.forEach {
            fallback.put(
                key = idGetter(it),
                value = it,
            )
        }
    } ?: fallback.read {
        kvCache.values(pagination = pagination)
    }

    /** Use cached keys for the requested ID page only when the source call fails. */
    override suspend fun getIdsByPagination(
        pagination: Pagination
    ): PaginationResult<Id> = actionWrapper.wrap {
        originalRepo.getIdsByPagination(pagination)
    }.getOrElse {
        fallback.read {
            kvCache.keys(pagination = pagination)
        }
    }

    /**
     * Cache a found record and evict [id] when the source reports it missing.
     *
     * @return The source result, including null for a miss, or the cached object on source failure.
     */
    override suspend fun getById(id: Id): RegisteredObject? = actionWrapper.wrap {
        originalRepo.getById(id)
    }.onSuccess {
        if (it == null) {
            fallback.evict(key = id)
        } else {
            fallback.put(
                key = idGetter(it),
                value = it,
            )
        }
    }.getOrElse {
        fallback.get(key = id)
    }

    /** Attempt one full refresh and discard its result. A failed source read preserves the existing cache. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}
