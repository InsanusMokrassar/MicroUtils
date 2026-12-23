package dev.inmo.micro_utils.repos.cache.fallback.keyvalue

import dev.inmo.micro_utils.coroutines.runCatchingSafely
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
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
 * Prefers source reads and falls back to a local map when a wrapped call fails. Individual
 * lookups and value pages update the map between full refreshes. Until the first complete
 * load, fallback pages and counts can reflect only a subset of the source.
 *
 * @param originalRepo Supplies current values, key pages and counts.
 * @param scope Owns the periodic refresh job.
 * @param kvCache Holds the fallback map, in memory by default.
 * @param recacheDelay Milliseconds to wait after each background refresh attempt.
 * @param actionWrapper Controls source reads requested by callers. Background refreshes bypass it.
 * @param idGetter Reconstructs the key for each value returned on a source page.
 */
open class AutoRecacheReadKeyValueRepo<Id, RegisteredObject>(
    protected val originalRepo: ReadKeyValueRepo<Id, RegisteredObject>,
    protected val scope: CoroutineScope,
    protected val kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
    protected val recacheDelay: Long = 60.seconds.inWholeMilliseconds,
    protected val actionWrapper: ActionWrapper = ActionWrapper.Direct,
    protected val idGetter: (RegisteredObject) -> Id
) : ReadKeyValueRepo<Id, RegisteredObject>, FallbackCacheRepo {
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
     * @param originalRepo Supplies current values, key pages and counts.
     * @param scope Owns the periodic refresh job.
     * @param originalCallTimeoutMillis Time limit in milliseconds for each wrapped source read.
     * @param kvCache Holds the fallback map, in memory by default.
     * @param recacheDelay Milliseconds to wait after each background refresh attempt.
     * @param idGetter Reconstructs the key for each value returned on a source page.
     */
    constructor(
        originalRepo: ReadKeyValueRepo<Id, RegisteredObject>,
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

    /** Use cached membership only when the source check fails. A successful false result takes precedence. */
    override suspend fun contains(key: Id): Boolean = actionWrapper.wrap {
        originalRepo.contains(key)
    }.getOrElse {
        kvCache.contains(key)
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

    /** Return the source count or, on failure, the number of locally stored keys. */
    override suspend fun count(): Long = actionWrapper.wrap {
        originalRepo.count()
    }.getOrElse {
        kvCache.count()
    }

    /**
     * Cache a non-null value and evict [k] on a successful null result. The lookup treats stored
     * nulls and missing keys alike.
     *
     * @return The source result, or the cached value if the source call fails.
     */
    override suspend fun get(k: Id): RegisteredObject? = actionWrapper.wrap {
        originalRepo.get(k)
    }.onSuccess {
        if (it == null) {
            kvCache.unset(toUnset = listOf(element = k))
        } else {
            kvCache.set(k, it)
        }
    }.getOrElse {
        kvCache.get(k)
    }

    /**
     * Cache each value from the source page under the key reconstructed by [idGetter]. If the
     * source call fails, page cached values in the requested direction.
     */
    override suspend fun values(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<RegisteredObject> = actionWrapper.wrap {
        originalRepo.values(pagination, reversed)
    }.getOrNull() ?.also {
        it.results.forEach {
            kvCache.set(idGetter(it), it)
        }
    } ?: kvCache.values(pagination, reversed)

    /** Request the key page from the source and use the same page and direction locally on failure. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Id> = actionWrapper.wrap {
        originalRepo.keys(pagination, reversed)
    }.getOrElse { kvCache.keys(pagination, reversed) }

    /** On source failure, page cached keys whose value equals [v], preserving the requested direction. */
    override suspend fun keys(
        v: RegisteredObject,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Id> = actionWrapper.wrap {
        originalRepo.keys(v, pagination, reversed)
    }.getOrElse { kvCache.keys(v, pagination, reversed) }

    /** Attempt one full refresh and discard its result. A failed source read preserves the existing cache. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}
