package dev.inmo.micro_utils.repos.cache.util

import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.actor
import dev.inmo.micro_utils.coroutines.runCatchingLogging
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

/**
 * Subscribe immediately to hot source flows. A source can emit several times while a cache write
 * holds the lock, so collectors only enqueue keys and never wait for the cache lock.
 *
 * @param scope Owns the subscriptions and the sequential refresh worker.
 * @param refresh Reload the current list for a key, including changes made after the notification.
 */
internal fun <Key, Value> KeyValuesRepo<Key, Value>.observeKeyChanges(
    scope: CoroutineScope,
    refresh: suspend (Key) -> Unit,
) {
    val pending = mutableSetOf<Key>()
    val mutex = Mutex()
    val changes = scope.actor<Key> { key ->
        // A change during the read must be able to schedule another refresh.
        mutex.withLock {
            pending.remove(element = key)
        }
        key.runCatchingLogging(errorMessageBuilder = { "Unable to refresh a KVs cache entry" }) {
            refresh(key)
        }
    }

    /** A batch may emit once per occurrence. Queue each pending key only once. */
    suspend fun enqueue(key: Key) {
        if (mutex.withLock { pending.add(element = key) }) {
            changes.send(element = key)
        }
    }

    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        onNewValue.collect { (key, _) ->
            enqueue(key = key)
        }
    }
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        onValueRemoved.collect { (key, _) ->
            enqueue(key = key)
        }
    }
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        onDataCleared.collect { key ->
            enqueue(key = key)
        }
    }
}
