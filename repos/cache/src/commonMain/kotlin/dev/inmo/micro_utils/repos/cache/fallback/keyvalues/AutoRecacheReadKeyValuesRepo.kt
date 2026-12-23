package dev.inmo.micro_utils.repos.cache.fallback.keyvalues

import dev.inmo.micro_utils.coroutines.runCatchingLogging
import dev.inmo.micro_utils.coroutines.runCatchingSafely
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.emptyPaginationResult
import dev.inmo.micro_utils.pagination.utils.getAllWithNextPaging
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

/** Periodically refresh a fallback list without access to source notifications. */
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

    val autoUpdateJob = scope.launch {
        while (isActive) {
            actualizeAll()

            delay(recacheDelay)
        }
    }

    constructor(
        originalRepo: ReadKeyValuesRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        originalCallTimeoutMillis: Long,
        kvCache: KeyValueRepo<Id, List<RegisteredObject>> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds
    ) : this(originalRepo, scope, kvCache, recacheDelay, ActionWrapper.Timeouted(originalCallTimeoutMillis))

    /** Serialize the entire snapshot read and replacement with notification processing. */
    protected open suspend fun actualizeAll(): Result<Unit> {
        return runCatchingLogging {
            refreshMutex.withLock {
                kvCache.actualizeAll(parentRepo = originalRepo)
            }
        }
    }

    override suspend fun contains(k: Id): Boolean = actionWrapper.wrap {
        originalRepo.contains(k)
    }.getOrElse {
        kvCache.contains(k)
    }

    override suspend fun count(): Long = actionWrapper.wrap {
        originalRepo.count()
    }.getOrElse {
        kvCache.getAll().values.sumOf { it.size.toLong() }
    }

    /** On failure, scan cached pages in order and apply the requested page and direction to matching keys. */
    override suspend fun keys(
        v: RegisteredObject,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Id> = actionWrapper.wrap {
        originalRepo.keys(
            v = v,
            pagination = pagination,
            reversed = reversed,
        )
    }.getOrElse {
        getAllWithNextPaging {
            kvCache.keys(pagination = it)
        }.filter {
            kvCache.get(k = it)?.contains(element = v) == true
        }.paginate(
            with = pagination,
            reversed = reversed,
        )
    }

    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Id> = actionWrapper.wrap {
        originalRepo.keys(pagination, reversed)
    }.getOrElse { kvCache.keys(pagination, reversed) }

    /** Cache complete lists in forward order. A partial page cannot establish the number or order of other values. */
    override suspend fun get(
        k: Id,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<RegisteredObject> = actionWrapper.wrap {
        originalRepo.get(
            k = k,
            pagination = pagination,
            reversed = reversed,
        )
    }.getOrNull()?.also { page ->
        when {
            page.objectsNumber == 0L -> kvCache.unset(toUnset = listOf(element = k))
            page.results.size.toLong() == page.objectsNumber -> kvCache.set(
                k = k,
                v = if (reversed) page.results.reversed() else page.results.toList(),
            )
        }
    } ?: kvCache.get(k = k)?.paginate(
        with = pagination,
        reversed = reversed,
    ) ?: emptyPaginationResult(basePagination = pagination)

    override suspend fun count(k: Id): Long = actionWrapper.wrap {
        originalRepo.count(k)
    }.getOrElse {
        kvCache.get(k) ?.size ?.toLong() ?: 0L
    }

    /** Reconcile membership after a successful lookup, evicting keys with no remaining cached values. */
    override suspend fun contains(
        k: Id,
        v: RegisteredObject,
    ): Boolean {
        return (actionWrapper.wrap {
            originalRepo.contains(
                k = k,
                v = v,
            )
        }.getOrNull()?.also { present ->
            val values = kvCache.get(k = k) ?: return@also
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
        }) ?: (kvCache.get(k = k)?.contains(element = v) == true)
    }

    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        actualizeAll()
    }
}
