package dev.inmo.micro_utils.repos.cache.util

import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map

/** Warning shared by the separate read and write KVs cache APIs. */
internal const val PARTIAL_KVS_CACHE_WARNING =
    "The repository has unresolvable data invalidation issues and will become private soon."

/** Copy the current ordered list for [key] into [cache], evicting keys without values. */
internal suspend fun <Key, Value> KeyValuesRepo<Key, Value>.refreshCacheKey(
    key: Key,
    cache: KeyValueRepo<Key, List<Value>>,
) {
    val values = getAll(k = key)
    if (values.isEmpty()) {
        cache.unset(toUnset = listOf(element = key))
    } else {
        cache.set(
            k = key,
            v = values,
        )
    }
}

/** Copy the current ordered list for [key] into [cache], evicting keys without values. */
internal suspend fun <Key, Value> KeyValuesRepo<Key, Value>.refreshCacheKey(
    key: Key,
    cache: KeyValueRepo<Key, List<Value>>,
    locker: SmartKeyRWLocker<Key>
) {
    val values = getAll(k = key)
    locker.withWriteLock(key) {
        if (values.isEmpty()) {
            cache.unset(toUnset = listOf(element = key))
        } else {
            cache.set(
                k = key,
                v = values,
            )
        }
    }
}

/** Subscribe to additions, removals and clears in that order, reloading each pending list once. */
internal fun <Key, Value> WriteKeyValuesRepo<Key, Value>.observeKeyChanges(
    scope: CoroutineScope,
    refresh: suspend (Key) -> Unit,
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
