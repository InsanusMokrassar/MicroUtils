package dev.inmo.micro_utils.repos.cache.fallback.keyvalues

import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.FallbackCacheRepo
import dev.inmo.micro_utils.repos.cache.util.PARTIAL_KVS_CACHE_WARNING
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import dev.inmo.micro_utils.repos.cache.util.refreshCacheKey
import dev.inmo.micro_utils.repos.pagination.maxPagePagination
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Mirrors successful list mutations to the fallback map. A readable [KeyValuesRepo] can also
 * supply current lists after source notifications. With a write-only source, changes made
 * outside this wrapper can leave cached lists stale.
 *
 * @param originalRepo Handles list mutations and may also expose reads for reconciliation.
 * @param scope Owns the optional subscriptions and per-key refresh worker.
 * @param kvCache Holds one ordered list per key, preserving repeated values.
 * @param observeChanges Enable subscriptions for readable sources. A combined wrapper can supply its own.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use AutoRecacheKeyValuesRepo with a KeyValuesRepo.")
open class AutoRecacheWriteKeyValuesRepo<Id, RegisteredObject>(
    protected val originalRepo: WriteKeyValuesRepo<Id, RegisteredObject>,
    protected val scope: CoroutineScope,
    protected val kvCache: KeyValueRepo<Id, List<RegisteredObject>>,
    observeChanges: Boolean = true,
) : WriteKeyValuesRepo<Id, RegisteredObject>, FallbackCacheRepo {
    /**
     * Subscribe to source changes when [originalRepo] also implements [KeyValuesRepo].
     *
     * @param originalRepo Handles mutations and publishes list changes.
     * @param scope Owns any change subscriptions and their refresh worker.
     * @param kvCache Storage for fallback lists, in memory by default.
     */
    constructor(
        originalRepo: WriteKeyValuesRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        kvCache: KeyValueRepo<Id, List<RegisteredObject>> = MapKeyValueRepo(),
    ) : this(
        originalRepo = originalRepo,
        scope = scope,
        kvCache = kvCache,
        observeChanges = true,
    )

    /** Removed key-value occurrences reported by the source. */
    override val onValueRemoved: Flow<Pair<Id, RegisteredObject>>
        get() = originalRepo.onValueRemoved

    /** Added key-value occurrences reported by the source, including repeats. */
    override val onNewValue: Flow<Pair<Id, RegisteredObject>>
        get() = originalRepo.onNewValue
    /** Source notifications identifying keys whose entire lists were cleared. */
    override val onDataCleared: Flow<Id>
        get() = originalRepo.onDataCleared

    init {
        if (observeChanges && originalRepo is KeyValuesRepo<Id, RegisteredObject>) {
            originalRepo.observeKeyChanges(scope = scope) { key ->
                originalRepo.refreshCacheKey(
                    key = key,
                    cache = kvCache,
                )
            }
        }
    }

    /** Keep the fallback entry absent when a replacement or removal leaves no values. */
    private suspend fun storeValues(
        key: Id,
        values: List<RegisteredObject>,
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

    /** Clear matching lists in the source, then scan cached keys to evict every list containing [v]. */
    override suspend fun clearWithValue(v: RegisteredObject) {
        originalRepo.clearWithValue(v)
        doForAllWithNextPaging(kvCache.maxPagePagination()) {
            kvCache.keys(it).also {
                it.results.forEach { id ->
                    kvCache.get(id) ?.takeIf { it.contains(v) } ?.let {
                        kvCache.unset(id)
                    }
                }
            }
        }
    }

    /** Evict the entire fallback list after the source clears [k]. */
    override suspend fun clear(k: Id) {
        originalRepo.clear(k)
        kvCache.unset(k)
    }

    /** Remove all occurrences of the requested values from each cached list after the source succeeds. */
    override suspend fun remove(toRemove: Map<Id, List<RegisteredObject>>) {
        originalRepo.remove(toRemove)
        toRemove.forEach { (k, v) ->
            storeValues(
                key = k,
                values = (kvCache.get(k) ?: return@forEach) - v,
            )
        }
    }

    /** After source removal, drop every [v] from cached lists and evict keys left without values. */
    override suspend fun removeWithValue(v: RegisteredObject) {
        originalRepo.removeWithValue(v)
        kvCache.getAll().forEach { (key, values) ->
            if (v in values) {
                storeValues(
                    key = key,
                    values = values - setOf(element = v),
                )
            }
        }
    }

    /** Store replacements in source order only after a successful write. */
    override suspend fun set(toSet: Map<Id, List<RegisteredObject>>) {
        originalRepo.set(toSet = toSet)
        toSet.forEach { (key, values) ->
            storeValues(
                key = key,
                values = values.toList(),
            )
        }
    }

    /**
     * Prepare the cached list plus the requested occurrences before appending to the source.
     * Prefer a fresh source list after success. If reads are unavailable or fail, store the
     * prepared list. Cancellation during the follow-up read propagates.
     */
    override suspend fun add(toAdd: Map<Id, List<RegisteredObject>>) {
        val updates = toAdd.filterValues {
            it.isNotEmpty()
        }.mapValues { (key, values) ->
            kvCache.get(k = key).orEmpty() + values
        }
        originalRepo.add(toAdd)
        updates.forEach { (key, values) ->
            val stored = if (originalRepo is KeyValuesRepo<Id, RegisteredObject>) {
                try {
                    originalRepo.getAll(k = key)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    values
                }
            } else {
                values
            }
            storeValues(
                key = key,
                values = stored,
            )
        }
    }

    /** Clear the fallback entries without mutating the source or cancelling subscriptions. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        kvCache.clear()
    }
}
