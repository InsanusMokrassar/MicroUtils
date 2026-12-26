package dev.inmo.micro_utils.repos.cache.util

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.runCatchingLogging
import dev.inmo.micro_utils.coroutines.subscribeBatches
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.WriteCRUDRepo
import dev.inmo.micro_utils.repos.WriteKeyValueRepo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keep processing after a request-local timeout, while respecting cancellation of the subscription. */
private suspend fun applyCacheChange(action: suspend () -> Unit) {
    try {
        action.runCatchingLogging(
            errorMessageBuilder = {
                "Unable to refresh the cache"
            },
        ) {
            action()
        }
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
    }
}

/** Evict missing keys before inserting replacements so a bounded cache can reuse their capacity. */
internal suspend fun <Key, Value> KeyValueRepo<Key, Value>.applyCacheBatch(
    toSet: Map<Key, Value>,
    toUnset: List<Key>,
) {
    if (toUnset.isNotEmpty()) {
        unset(toUnset = toUnset)
    }
    if (toSet.isNotEmpty()) {
        set(toSet = toSet)
    }
}

/**
 * Resolve each affected key once and issue one update for the entire batch.
 * A failed background lookup leaves its key untouched without losing unrelated updates.
 * Foreground calls propagate failures to their caller.
 */
internal suspend fun <Key, Value> refreshCacheBatch(
    keys: Collection<Key>,
    background: Boolean,
    read: suspend (Key) -> Value?,
    update: suspend (Map<Key, Value>, List<Key>) -> Unit,
) {
    val toSet = mutableMapOf<Key, Value>()
    val toUnset = mutableListOf<Key>()

    suspend fun resolve(key: Key) {
        val value = read(key)
        if (value == null) {
            toUnset.add(element = key)
        } else {
            toSet[key] = value
        }
    }

    for (key in keys) {
        if (background) {
            applyCacheChange {
                resolve(key = key)
            }
        } else {
            resolve(key = key)
        }
    }
    if (toSet.isNotEmpty() || toUnset.isNotEmpty()) {
        update(
            toSet,
            toUnset,
        )
    }
}

/**
 * Attach to all hot flows immediately and feed their keys to one sequential batch consumer.
 * Retain only one outstanding notification per key. Remove the batch from the pending set before
 * reading so a change during a lookup schedules another refresh.
 *
 * @return Separate subscription jobs in source order. Cancelling all of them stops active reads.
 */
internal fun <Key> observeKeyChanges(
    scope: CoroutineScope,
    keys: List<Flow<Key>>,
    refresh: suspend (List<Key>) -> Unit,
): List<Job> {
    val pending = mutableSetOf<Key>()
    val mutex = Mutex()
    val changes = Channel<Key>(capacity = Channel.UNLIMITED)
    val worker = changes.receiveAsFlow().subscribeBatches(scope = scope) { batch ->
        mutex.withLock {
            batch.forEach {
                pending.remove(element = it)
            }
        }
        applyCacheChange {
            refresh(batch)
        }
    }

    val subscriptions = keys.map { flow ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            flow.collect { key ->
                val added = mutex.withLock {
                    pending.add(element = key)
                }
                if (added) {
                    changes.send(element = key)
                }
            }
        }
    }
    // Drain finite flows normally, but stop an in-flight lookup when subscriptions are cancelled.
    scope.launch {
        subscriptions.joinAll()
        if (subscriptions.any {
            it.isCancelled
        }) {
            worker.cancel()
        }
        changes.close()
    }
    return subscriptions
}

/** Write-only sources must use the event payloads because there is no lookup API. */
private fun <T> Flow<T>.observeWrites(
    scope: CoroutineScope,
    apply: suspend (List<T>) -> Unit,
): Job = subscribeBatches(scope = scope) { batch ->
    applyCacheChange {
        apply(batch)
    }
}

/** Reload affected keys from a readable source, combining notifications across all its flows. */
private fun <Key, Value> observeEntries(
    scope: CoroutineScope,
    keys: List<Flow<Key>>,
    read: suspend (Key) -> Value?,
    update: suspend (Map<Key, Value>, List<Key>) -> Unit,
): List<Job> = observeKeyChanges(
    scope = scope,
    keys = keys,
) { batch ->
    refreshCacheBatch(
        keys = batch,
        background = true,
        read = read,
        update = update,
    )
}

/** Observe assignment and removal keys in the same order as the returned subscription jobs. */
internal fun <Key, Value> KeyValueRepo<Key, Value>.changedKeys(): List<Flow<Key>> = listOf(
    onNewValue.map {
        it.first
    },
    onValueRemoved,
)

/** Refresh readable sources by key. For write-only sources keep the last assignment per key. */
internal fun <Key, Value> WriteKeyValueRepo<Key, Value>.observeKeyChanges(
    scope: CoroutineScope,
    update: suspend (Map<Key, Value>, List<Key>) -> Unit,
): List<Job> {
    if (this is KeyValueRepo<Key, Value>) {
        return observeEntries(
            scope = scope,
            keys = changedKeys(),
            read = ::get,
            update = update,
        )
    }

    return listOf(
        onNewValue.observeWrites(scope = scope) {
            update(
                it.toMap(),
                emptyList(),
            )
        },
        onValueRemoved.observeWrites(scope = scope) {
            update(
                emptyMap(),
                it.distinct(),
            )
        },
    )
}

/** Fetch source entries outside [locker] and lock once to update [cache]. */
internal fun <Key, Value> WriteKeyValueRepo<Key, Value>.observeKeyChanges(
    scope: CoroutineScope,
    cache: KeyValueRepo<Key, Value>,
    locker: SmartRWLocker,
): List<Job> = observeKeyChanges(scope = scope) { toSet, toUnset ->
    locker.withWriteLock {
        cache.applyCacheBatch(
            toSet = toSet,
            toUnset = toUnset,
        )
    }
}

/**
 * Resolve changed IDs against the current source, including after deletion and recreation.
 * Public flows stay independent of cache batching.
 *
 * @param refresh Resolve a readable source batch with any consistency checks required by the cache.
 * @param update Apply event payloads directly when no lookups are available.
 * @return Creation, update and deletion subscriptions, in that order.
 */
internal fun <ObjectType, IdType, InputType> WriteCRUDRepo<ObjectType, IdType, InputType>.observeKeyChanges(
    scope: CoroutineScope,
    idGetter: (ObjectType) -> IdType,
    update: suspend (Map<IdType, ObjectType>, List<IdType>) -> Unit,
    refresh: suspend (List<IdType>, suspend (IdType) -> ObjectType?) -> Unit = { ids, read ->
        refreshCacheBatch(
            keys = ids,
            background = true,
            read = read,
            update = update,
        )
    },
): List<Job> {
    if (this is CRUDRepo<ObjectType, IdType, InputType>) {
        return observeKeyChanges(
            scope = scope,
            keys = listOf(
                newObjectsFlow.map {
                    idGetter(it)
                },
                updatedObjectsFlow.map {
                    idGetter(it)
                },
                deletedObjectsIdsFlow,
            ),
        ) { batch ->
            refresh(
                batch,
                ::getById,
            )
        }
    }

    val save: suspend (List<ObjectType>) -> Unit = { records ->
        update(
            records.associateBy(keySelector = idGetter),
            emptyList(),
        )
    }
    return listOf(
        newObjectsFlow.observeWrites(
            scope = scope,
            apply = save,
        ),
        updatedObjectsFlow.observeWrites(
            scope = scope,
            apply = save,
        ),
        deletedObjectsIdsFlow.observeWrites(scope = scope) {
            update(
                emptyMap(),
                it.distinct(),
            )
        },
    )
}
