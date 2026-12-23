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

/** A write-only source cannot supply the current list after an external write. */
@Deprecated(message = "$PARTIAL_KVS_CACHE_WARNING Use AutoRecacheKeyValuesRepo with a KeyValuesRepo.")
open class AutoRecacheWriteKeyValuesRepo<Id, RegisteredObject> (
    protected val originalRepo: WriteKeyValuesRepo<Id, RegisteredObject>,
    protected val scope: CoroutineScope,
    protected val kvCache: KeyValueRepo<Id, List<RegisteredObject>>,
    observeChanges: Boolean = true,
) : WriteKeyValuesRepo<Id, RegisteredObject>, FallbackCacheRepo {
    /** Standalone writers can reconcile events only when the source also implements [KeyValuesRepo]. */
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

    override val onValueRemoved: Flow<Pair<Id, RegisteredObject>>
        get() = originalRepo.onValueRemoved

    override val onNewValue: Flow<Pair<Id, RegisteredObject>>
        get() = originalRepo.onNewValue

    /** Clearing a recreated key produces a new event even when the key equals the previous one. */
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

    override suspend fun clear(k: Id) {
        originalRepo.clear(k)
        kvCache.unset(k)
    }

    /** Remove every requested pair from cached lists, including repeated values. */
    override suspend fun remove(toRemove: Map<Id, List<RegisteredObject>>) {
        originalRepo.remove(toRemove = toRemove)
        toRemove.forEach { (k, v) ->
            storeValues(
                key = k,
                values = (kvCache.get(k = k) ?: return@forEach) - v,
            )
        }
    }

    /** Drop all copies of [v] from the fallback, including the last value of a key. */
    override suspend fun removeWithValue(v: RegisteredObject) {
        originalRepo.removeWithValue(v = v)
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

    /** Prefer the complete list on a cold cache. Keep the accepted batch if a follow-up read fails. */
    override suspend fun add(toAdd: Map<Id, List<RegisteredObject>>) {
        val updates = toAdd.filterValues {
            it.isNotEmpty()
        }.mapValues { (key, values) ->
            kvCache.get(k = key).orEmpty() + values
        }
        originalRepo.add(toAdd = toAdd)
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

    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        kvCache.clear()
    }
}
