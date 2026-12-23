package dev.inmo.micro_utils.repos.cache.fallback.crud

import dev.inmo.micro_utils.coroutines.runCatchingSafely
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import dev.inmo.micro_utils.repos.cache.FallbackCacheRepo
import dev.inmo.micro_utils.repos.cache.util.ActualizeAllClearMode
import dev.inmo.micro_utils.repos.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

/**
 * Tries each read against the source and answers failed calls from a local ID-to-record map.
 * Successful object reads update the map. Periodic full refreshes replace it, so the fallback
 * may be incomplete before the first successful load or stale after a failed refresh.
 *
 * @param originalRepo Supplies records, ID pages and counts.
 * @param scope Owns the periodic refresh job.
 * @param kvCache Stores the fallback records by ID, in memory by default.
 * @param recacheDelay Milliseconds to wait after each background refresh attempt.
 * @param actionWrapper Controls source reads requested by callers. Background refreshes bypass it.
 * @param idGetter Extracts the stored ID from a record returned by a lookup or page.
 */
open class AutoRecacheReadCRUDRepo<RegisteredObject, Id>(
    protected val originalRepo: ReadCRUDRepo<RegisteredObject, Id>,
    protected val scope: CoroutineScope,
    protected val kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
    protected val recacheDelay: Long = 60.seconds.inWholeMilliseconds,
    protected val actionWrapper: ActionWrapper = ActionWrapper.Direct,
    protected val idGetter: (RegisteredObject) -> Id
) : ReadCRUDRepo<RegisteredObject, Id>, FallbackCacheRepo {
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
     * Read the full source map before clearing the cache. This refresh bypasses [actionWrapper].
     *
     * @return A failed result if loading or replacing the snapshot fails.
     */
    protected open suspend fun actualizeAll(): Result<Unit> {
        return runCatchingSafely {
            kvCache.actualizeAll(originalRepo)
        }
    }

    /** Use source membership when available and consult cached IDs only if that call fails. */
    override suspend fun contains(id: Id): Boolean = actionWrapper.wrap {
        originalRepo.contains(id)
    }.getOrElse {
        kvCache.contains(id)
    }

    /**
     * Replace the cached map after a successful source read, including an empty result.
     * Return the current cached map if the source call fails.
     */
    override suspend fun getAll(): Map<Id, RegisteredObject> = actionWrapper.wrap {
        originalRepo.getAll()
    }.onSuccess {
        kvCache.actualizeAll(clearMode = ActualizeAllClearMode.BeforeSet) { it }
    }.getOrElse {
        kvCache.getAll()
    }

    /** Return the source count or, on failure, the number of cached IDs. */
    override suspend fun count(): Long = actionWrapper.wrap {
        originalRepo.count()
    }.getOrElse {
        kvCache.count()
    }

    /** Cache every record on a successful source page. On failure, page the local records in cache order. */
    override suspend fun getByPagination(
        pagination: Pagination
    ): PaginationResult<RegisteredObject> = actionWrapper.wrap {
        originalRepo.getByPagination(pagination)
    }.getOrNull() ?.also {
        it.results.forEach {
            kvCache.set(idGetter(it), it)
        }
    } ?: kvCache.values(pagination)

    /** Use cached keys for the requested ID page only when the source call fails. */
    override suspend fun getIdsByPagination(
        pagination: Pagination
    ): PaginationResult<Id> = actionWrapper.wrap {
        originalRepo.getIdsByPagination(pagination)
    }.getOrElse { kvCache.keys(pagination) }

    /**
     * Cache a found record and evict [id] when the source reports it missing.
     *
     * @return The source result, including null for a miss, or the cached object on source failure.
     */
    override suspend fun getById(id: Id): RegisteredObject? = actionWrapper.wrap {
        originalRepo.getById(id)
    }.onSuccess {
        if (it == null) {
            kvCache.unset(toUnset = listOf(element = id))
        } else {
            kvCache.set(idGetter(it), it)
        }
    }.getOrElse {
        kvCache.get(id)
    }

    /** Attempt one full refresh and discard its result. A failed source read preserves the existing cache. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}
