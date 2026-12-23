package dev.inmo.micro_utils.repos.cache.fallback.keyvalues

import dev.inmo.micro_utils.coroutines.runCatchingLogging
import dev.inmo.micro_utils.coroutines.runCatchingSafely
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.createPaginationResult
import dev.inmo.micro_utils.pagination.doWithPagination
import dev.inmo.micro_utils.pagination.emptyPaginationResult
import dev.inmo.micro_utils.pagination.firstIndex
import dev.inmo.micro_utils.pagination.nextPageIfNotEmptyOrLastPage
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import dev.inmo.micro_utils.repos.cache.util.PARTIAL_KVS_CACHE_WARNING
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import dev.inmo.micro_utils.repos.cache.FallbackCacheRepo
import dev.inmo.micro_utils.repos.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds

/**
 * Tries source reads before consulting cached lists. Successful pages replace a list only
 * when they contain all occurrences. Periodic snapshots rebuild the full map. Until a snapshot
 * succeeds, fallback queries can return a subset of the source data.
 *
 * @param originalRepo Supplies lists, matching keys and occurrence counts.
 * @param scope Owns the periodic refresh job.
 * @param kvCache Stores lists in forward order, including repeated values.
 * @param recacheDelay Milliseconds to wait after each background refresh attempt.
 * @param actionWrapper Controls source reads requested by callers. Background refreshes bypass it.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use AutoRecacheKeyValuesRepo with a KeyValuesRepo.")
open class AutoRecacheReadKeyValuesRepo<Id, RegisteredObject>(
    protected val originalRepo: ReadKeyValuesRepo<Id, RegisteredObject>,
    protected val scope: CoroutineScope,
    protected val kvCache: KeyValueRepo<Id, List<RegisteredObject>> = MapKeyValueRepo(),
    protected val recacheDelay: Long = 60.seconds.inWholeMilliseconds,
    protected val actionWrapper: ActionWrapper = ActionWrapper.Direct
) : ReadKeyValuesRepo<Id, RegisteredObject>, FallbackCacheRepo {
    /** Keep a slow snapshot from replacing a more recent per-key refresh. */
    internal val refreshMutex = Mutex()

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
     * @param originalRepo Supplies lists, matching keys and occurrence counts.
     * @param scope Owns the periodic refresh job.
     * @param originalCallTimeoutMillis Time limit in milliseconds for each wrapped source read.
     * @param kvCache Stores lists in forward order, including repeated values.
     * @param recacheDelay Milliseconds to wait after each background refresh attempt.
     */
    constructor(
        originalRepo: ReadKeyValuesRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        originalCallTimeoutMillis: Long,
        kvCache: KeyValueRepo<Id, List<RegisteredObject>> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds
    ) : this(originalRepo, scope, kvCache, recacheDelay, ActionWrapper.Timeouted(originalCallTimeoutMillis))

    /**
     * Load and replace all lists under [refreshMutex], independently of [actionWrapper]. Log
     * failures and propagate cancellation.
     *
     * @return The outcome of loading and storing the snapshot.
     */
    protected open suspend fun actualizeAll(): Result<Unit> {
        return runCatchingLogging {
            refreshMutex.withLock {
                kvCache.actualizeAll(originalRepo)
            }
        }
    }

    /** Ask the source whether [k] exists and check the local map only on failure. */
    override suspend fun contains(k: Id): Boolean = actionWrapper.wrap {
        originalRepo.contains(k)
    }.getOrElse {
        kvCache.contains(k)
    }

    /** Use the source total or sum cached list lengths on failure, including repeated occurrences. */
    override suspend fun count(): Long = actionWrapper.wrap {
        originalRepo.count()
    }.getOrElse {
        kvCache.getAll().values.sumOf { it.size.toLong() }
    }

    /**
     * On source failure, read cached key pages in the requested order until [pagination] is full.
     * Count matches in the remaining value pages to keep [PaginationResult.objectsNumber] exact.
     * Multiple occurrences of [v] contribute a single key.
     */
    override suspend fun keys(
        v: RegisteredObject,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Id> = actionWrapper.wrap {
        originalRepo.keys(v, pagination, reversed)
    }.getOrElse {
        val results = mutableListOf<Id>()
        var matches = 0L

        doWithPagination { page ->
            if (results.size == pagination.size) {
                val values = kvCache.values(
                    pagination = page,
                    reversed = reversed,
                )
                matches += values.results.count {
                    v in it
                }
                return@doWithPagination values.nextPageIfNotEmptyOrLastPage()
            }

            val keys = kvCache.keys(
                pagination = page,
                reversed = reversed,
            )
            for (key in keys.results) {
                if (kvCache.get(k = key)?.contains(element = v) != true) continue
                if (matches >= pagination.firstIndex && results.size < pagination.size) {
                    results.add(element = key)
                }
                matches++
            }
            keys.nextPageIfNotEmptyOrLastPage()
        }

        results.createPaginationResult(
            pagination = pagination,
            commonObjectsNumber = matches,
        )
    }

    /** Read the source key page, falling back to the same page and direction in cache order. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Id> = actionWrapper.wrap {
        originalRepo.keys(pagination, reversed)
    }.getOrElse { kvCache.keys(pagination, reversed) }

    /**
     * On success, evict [k] for a zero total or cache a complete page in forward order. A partial
     * page leaves the cached list intact. On failure, page the cached list in the requested direction
     * or return an empty page for a missing key.
     */
    override suspend fun get(
        k: Id,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<RegisteredObject> = actionWrapper.wrap {
        originalRepo.get(k, pagination, reversed)
    }.getOrNull() ?.also { page ->
        when {
            page.objectsNumber == 0L -> kvCache.unset(toUnset = listOf(element = k))
            page.results.size.toLong() == page.objectsNumber -> kvCache.set(
                k = k,
                v = if (reversed) page.results.reversed() else page.results.toList(),
            )
        }
    } ?: kvCache.get(k) ?.paginate(pagination, reversed) ?: emptyPaginationResult(pagination)

    /** Use the source count or the length of the cached list, defaulting to zero on a cache miss. */
    override suspend fun count(k: Id): Long = actionWrapper.wrap {
        originalRepo.count(k)
    }.getOrElse {
        kvCache.get(k) ?.size ?.toLong() ?: 0L
    }

    /**
     * Use cached membership if the source check fails. When a successful check disagrees with
     * an existing cached list, remove all stale occurrences or try to reload the list to recover
     * a missing value and its position.
     */
    override suspend fun contains(k: Id, v: RegisteredObject): Boolean {
        return (actionWrapper.wrap {
            originalRepo.contains(k, v)
        }.getOrNull() ?.also { present ->
            val values = kvCache.get(k) ?: return@also
            if (present != (v in values)) {
                val updated = if (present) {
                    actionWrapper.wrap {
                        originalRepo.getAll(k = k)
                    }.getOrNull() ?: return@also
                } else {
                    values - setOf(element = v)
                }
                if (updated.isEmpty()) {
                    kvCache.unset(toUnset = listOf(element = k))
                } else {
                    kvCache.set(
                        k = k,
                        v = updated,
                    )
                }
            }
        }) ?: (kvCache.get(k) ?.contains(v) == true)
    }

    /** Attempt one full refresh and discard its result. A failed source read preserves the existing cache. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}
