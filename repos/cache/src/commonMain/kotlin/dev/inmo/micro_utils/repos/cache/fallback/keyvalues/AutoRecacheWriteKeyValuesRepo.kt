package dev.inmo.micro_utils.repos.cache.fallback.keyvalues

import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.FallbackCacheRepo
import dev.inmo.micro_utils.repos.cache.fallback.FallbackStorage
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
                fallback.write(key = key) {
                    originalRepo.refreshCacheKey(
                        key = key,
                        cache = kvCache,
                    )
                }
            }
        }
    }

    /** Store or evict one list while the caller holds the fallback write lock. */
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
        fallback.write {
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
    }

    /** Evict the entire fallback list after the source clears [k]. */
    override suspend fun clear(k: Id) {
        originalRepo.clear(k)
        fallback.evict(key = k)
    }

    /** Remove all occurrences of the requested values from each cached list after the source succeeds. */
    override suspend fun remove(toRemove: Map<Id, List<RegisteredObject>>) {
        originalRepo.remove(toRemove)
        fallback.writeBatch(keys = toRemove.keys) {
            toRemove.forEach { (k, v) ->
                storeValues(
                    key = k,
                    values = (kvCache.get(k) ?: return@forEach) - v,
                )
            }
        }
    }

    /** After source removal, drop every [v] from cached lists and evict keys left without values. */
    override suspend fun removeWithValue(v: RegisteredObject) {
        originalRepo.removeWithValue(v)
        fallback.write {
            kvCache.getAll().forEach { (key, values) ->
                if (v in values) {
                    storeValues(
                        key = key,
                        values = values - setOf(element = v),
                    )
                }
            }
        }
    }

    /** Store replacements in source order only after a successful write. */
    override suspend fun set(toSet: Map<Id, List<RegisteredObject>>) {
        originalRepo.set(toSet = toSet)
        fallback.writeBatch(keys = toSet.keys) {
            toSet.forEach { (key, values) ->
                storeValues(
                    key = key,
                    values = values.toList(),
                )
            }
        }
    }

    /**
     * Append to the source outside the fallback lock so unbuffered events can be consumed.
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
            updates.forEach { (key, values) ->
                val stored = if (originalRepo is KeyValuesRepo<Id, RegisteredObject>) {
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
                storeValues(
                    key = key,
                    values = stored,
                )
            }
        }
    }

    /** Clear the fallback entries without mutating the source or cancelling subscriptions. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        fallback.clear()
    }
}
