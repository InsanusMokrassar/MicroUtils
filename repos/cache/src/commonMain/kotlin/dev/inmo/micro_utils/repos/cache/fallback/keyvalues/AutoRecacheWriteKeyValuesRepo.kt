package dev.inmo.micro_utils.repos.cache.fallback.keyvalues

import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.FallbackCacheRepo
import dev.inmo.micro_utils.repos.cache.fallback.FallbackStorage
import dev.inmo.micro_utils.repos.cache.util.PARTIAL_KVS_CACHE_WARNING
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import dev.inmo.micro_utils.repos.cache.util.refreshCacheKeys
import dev.inmo.micro_utils.repos.cache.util.updateCachedLists
import dev.inmo.micro_utils.repos.pagination.maxPagePagination
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Mirrors successful list mutations in batches to the fallback map. A readable [KeyValuesRepo] can also
 * supply current lists after source notifications. With a write-only source, changes made
 * outside this wrapper can leave cached lists stale.
 *
 * @param originalRepo Handles list mutations and may also expose reads for reconciliation.
 * @param scope Owns the optional subscriptions and batch refresh worker.
 * @param fallback Holds one ordered list per key, preserving repeated values.
 * @param observeChanges Enable subscriptions for readable sources. A combined wrapper can supply its own.
 */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use AutoRecacheKeyValuesRepo with a KeyValuesRepo.")
open class AutoRecacheWriteKeyValuesRepo<Id, RegisteredObject> internal constructor(
    protected val originalRepo: WriteKeyValuesRepo<Id, RegisteredObject>,
    protected val scope: CoroutineScope,
    private val fallback: FallbackStorage<Id, List<RegisteredObject>>,
    observeChanges: Boolean,
) : WriteKeyValuesRepo<Id, RegisteredObject>, FallbackCacheRepo {
    /** Coordinate foreground calls and background jobs using a private fallback lock. */
    constructor(
        originalRepo: WriteKeyValuesRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        kvCache: KeyValueRepo<Id, List<RegisteredObject>>,
        observeChanges: Boolean = true,
    ) : this(
        originalRepo = originalRepo,
        scope = scope,
        fallback = FallbackStorage(storage = kvCache),
        observeChanges = observeChanges,
    )

    /** Original storage for subclasses. Direct access bypasses the fallback lock. */
    protected val kvCache: KeyValueRepo<Id, List<RegisteredObject>> = fallback.storage

    /** Forward completed source writes independently of background fallback refreshes. */
    override val onListsChanged
        get() = originalRepo.onListsChanged

    /** Preserve list assignments even when the backing source reports deletions separately. */
    override val onListAssigned
        get() = originalRepo.onListAssigned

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
            originalRepo.observeKeyChanges(scope = scope) { keys ->
                fallback.writeBatch(keys = keys) {
                    originalRepo.refreshCacheKeys(
                        keys = keys,
                        cache = kvCache,
                        background = true,
                    )
                }
            }
        }
    }

    /** Evict matching lists together after scanning all pages so removals do not shift the next page. */
    override suspend fun clearWithValue(v: RegisteredObject) {
        originalRepo.clearWithValue(v = v)
        fallback.write {
            val removed = mutableListOf<Id>()
            doForAllWithNextPaging(kvCache.maxPagePagination()) { page ->
                kvCache.keys(pagination = page).also {
                    it.results.filterTo(destination = removed) { id ->
                        kvCache.get(k = id)?.contains(v) == true
                    }
                }
            }
            if (removed.isNotEmpty()) {
                kvCache.unset(toUnset = removed)
            }
        }
    }

    /** Evict the entire fallback list after the source clears [k]. */
    override suspend fun clear(k: Id) {
        originalRepo.clear(k)
        fallback.evict(key = k)
    }

    /** Remove the requested occurrences from all affected lists in one cache batch. */
    override suspend fun remove(toRemove: Map<Id, List<RegisteredObject>>) {
        originalRepo.remove(toRemove)
        fallback.writeBatch(keys = toRemove.keys) {
            kvCache.updateCachedLists(keys = toRemove.keys) { key ->
                kvCache.get(k = key)?.minus(toRemove.getValue(key = key))
            }
        }
    }

    /** After source removal, batch the shortened lists and evict keys left without values. */
    override suspend fun removeWithValue(v: RegisteredObject) {
        originalRepo.removeWithValue(v)
        fallback.write {
            val lists = kvCache.getAll()
            kvCache.updateCachedLists(keys = lists.keys) { key ->
                val values = lists.getValue(key = key)
                if (v in values) {
                    values - setOf(element = v)
                } else {
                    null
                }
            }
        }
    }

    /** Store replacements and evict empty lists together after a successful source write. */
    override suspend fun set(toSet: Map<Id, List<RegisteredObject>>) {
        originalRepo.set(toSet = toSet)
        fallback.writeBatch(keys = toSet.keys) {
            kvCache.updateCachedLists(keys = toSet.keys) { key ->
                toSet.getValue(key = key).toList()
            }
        }
    }

    /**
     * Append outside the fallback lock, then update all affected lists in one cache batch.
     * For a write-only source, read and extend the current fallback list under the same lock.
     * For a readable source, prefer a fresh list, falling back to the pre-write list plus
     * the requested occurrences if reloading fails. Cancellation propagates.
     */
    override suspend fun add(toAdd: Map<Id, List<RegisteredObject>>) {
        val updates = toAdd.filterValues {
            it.isNotEmpty()
        }
        val before = if (originalRepo is KeyValuesRepo<Id, RegisteredObject>) {
            updates.mapValues { (key, _) ->
                fallback.get(key = key).orEmpty()
            }
        } else {
            null
        }

        originalRepo.add(toAdd = toAdd)
        fallback.writeBatch(keys = updates.keys) {
            kvCache.updateCachedLists(keys = updates.keys) { key ->
                val values = updates.getValue(key = key)
                if (originalRepo is KeyValuesRepo<Id, RegisteredObject>) {
                    try {
                        originalRepo.getAll(k = key)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        before?.get(key).orEmpty() + values
                    }
                } else {
                    kvCache.get(k = key).orEmpty() + values
                }
            }
        }
    }

    /** Clear the fallback entries without mutating the source or cancelling subscriptions. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        fallback.clear()
    }
}
