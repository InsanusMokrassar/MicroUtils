package dev.inmo.micro_utils.repos.cache.util

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map

/** Warning shared by the separate read and write KVs cache APIs. */
internal const val PARTIAL_KVS_CACHE_WARNING =
    "The repository has unresolvable data invalidation issues and will become private soon."

/**
 * Refresh ordered lists in one batch under the caller's lock. Empty lists evict their keys.
 * Background reads skip failed keys while explicit writes propagate failures.
 */
internal suspend fun <Key, Value> KeyValuesRepo<Key, Value>.refreshCacheKeys(
    keys: Collection<Key>,
    cache: KeyValueRepo<Key, List<Value>>,
    background: Boolean = false,
) = refreshCacheBatch(
    keys = keys,
    background = background,
    read = { key ->
        getAll(k = key).takeIf {
            it.isNotEmpty()
        }
    },
    update = cache::applyCacheBatch,
)

/**
 * Apply list changes under the caller's write lock. A null result skips the key, an empty
 * list evicts it and all other lists retain the order and multiplicity supplied by [resolve].
 */
internal suspend fun <Key, Value> KeyValueRepo<Key, List<Value>>.updateCachedLists(
    keys: Collection<Key>,
    resolve: suspend (Key) -> List<Value>?,
) {
    val toSet = mutableMapOf<Key, List<Value>>()
    val toUnset = mutableListOf<Key>()
    for (key in keys) {
        val values = resolve(key) ?: continue
        if (values.isEmpty()) {
            toUnset.add(element = key)
        } else {
            toSet[key] = values
        }
    }
    applyCacheBatch(
        toSet = toSet,
        toUnset = toUnset,
    )
}

/** Remove all occurrences confirmed absent from the source without disturbing remaining values. */
internal suspend fun <Key, Value> KeyValuesRepo<Key, Value>.removeCachedValues(
    toRemove: Map<Key, List<Value>>,
    cache: KeyValueRepo<Key, List<Value>>,
) {
    cache.updateCachedLists(keys = toRemove.keys) { key ->
        val removed = toRemove.getValue(key = key).filterNot { value ->
            contains(
                k = key,
                v = value,
            )
        }.toSet()
        if (removed.isEmpty()) {
            null
        } else {
            cache.get(k = key).orEmpty() - removed
        }
    }
}

/** Combine additions, removals and clears into batches of distinct keys in first-seen order. */
internal fun <Key, Value> KeyValuesRepo<Key, Value>.observeKeyChanges(
    scope: CoroutineScope,
    refresh: suspend (List<Key>) -> Unit,
): List<Job> = observeKeyChanges(
    scope = scope,
    keys = listOf(
        onNewValue.map {
            it.first
        },
        onValueRemoved.map {
            it.first
        },
        onDataCleared,
    ),
    refresh = refresh,
)

/** Lock once for the entire refresh so that snapshots cannot overwrite a newer list mid-batch. */
internal fun <Key, Value> KeyValuesRepo<Key, Value>.observeKeyChanges(
    scope: CoroutineScope,
    cache: KeyValueRepo<Key, List<Value>>,
    locker: SmartRWLocker,
): List<Job> = observeKeyChanges(scope = scope) { keys ->
    locker.withWriteLock {
        refreshCacheKeys(
            keys = keys,
            cache = cache,
            background = true,
        )
    }
}
