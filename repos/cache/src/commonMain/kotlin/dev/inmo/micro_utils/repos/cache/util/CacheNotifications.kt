package dev.inmo.micro_utils.repos.cache.util

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.runCatchingLogging
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.WriteCRUDRepo
import dev.inmo.micro_utils.repos.WriteKeyValueRepo
import dev.inmo.micro_utils.repos.set
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keep processing after a request-local timeout, while respecting cancellation of the subscription. */
private suspend fun <T> T.applyCacheChange(action: suspend (T) -> Unit) {
    try {
        runCatchingLogging(errorMessageBuilder = { "Unable to refresh a cache entry" }) {
            action(this)
        }
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
    }
}

/**
 * Attach to every hot flow before returning. Collectors only enqueue keys, so a source
 * can finish publishing an unbuffered batch while a cache update is waiting for a lock.
 *
 * @param scope Owns the subscriptions and the sequential refresh worker.
 * @param keys Source flows mapped to the keys affected by each change.
 * @param refresh Read the current state once per pending key. A change during the read
 * schedules another refresh even if the first one has not yet completed.
 * @return A separate subscription job for each flow in argument order.
 */
internal fun <Key> observeKeyChanges(
    scope: CoroutineScope,
    keys: List<Flow<Key>>,
    refresh: suspend (Key) -> Unit,
): List<Job> {
    val pending = mutableSetOf<Key>()
    val mutex = Mutex()
    val changes = Channel<Key>(capacity = Channel.UNLIMITED)
    val worker = scope.launch {
        for (key in changes) {
            mutex.withLock {
                pending.remove(element = key)
            }
            key.applyCacheChange(action = refresh)
        }
    }

    val subscriptions = keys.map { flow ->
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            flow.collect { key ->
                if (mutex.withLock { pending.add(element = key) }) {
                    changes.send(element = key)
                }
            }
        }
    }
    // Drain finite flows normally, but stop an in-flight lookup when subscriptions are cancelled.
    scope.launch {
        subscriptions.joinAll()
        if (subscriptions.any { it.isCancelled }) {
            worker.cancel()
        }
        changes.close()
    }
    return subscriptions
}

/** Apply each event directly when a write-only delegate cannot supply the current entry. */
private fun <T> Flow<T>.observeWrites(
    scope: CoroutineScope,
    apply: suspend (T) -> Unit,
): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
    collect { event ->
        event.applyCacheChange(action = apply)
    }
}

/**
 * Refresh readable sources by key to handle delayed removals after a replacement.
 * A write-only source supplies the assignment and removal payloads directly.
 *
 * @return Assignment and removal subscriptions, in that order.
 */
internal fun <Key, Value> WriteKeyValueRepo<Key, Value>.observeKeyChanges(
    scope: CoroutineScope,
    store: suspend (Key, Value) -> Unit,
    evict: suspend (Key) -> Unit,
): List<Job> {
    if (this is KeyValueRepo<Key, Value>) {
        return observeKeyChanges(
            scope = scope,
            keys = listOf(
                onNewValue.map {
                    it.first
                },
                onValueRemoved,
            ),
        ) { key ->
            val value = get(k = key)
            if (value == null) evict(key) else store(key, value)
        }
    }

    return listOf(
        onNewValue.observeWrites(scope = scope) { (key, value) ->
            store(key, value)
        },
        onValueRemoved.observeWrites(
            scope = scope,
            apply = evict,
        ),
    )
}

/** Fetch source entries outside [locker] and lock only while updating [cache]. */
internal fun <Key, Value> WriteKeyValueRepo<Key, Value>.observeKeyChanges(
    scope: CoroutineScope,
    cache: KeyValueRepo<Key, Value>,
    locker: SmartRWLocker,
): List<Job> = observeKeyChanges(
    scope = scope,
    store = { key, value ->
        locker.withWriteLock {
            cache.set(
                k = key,
                v = value,
            )
        }
    },
    evict = { key ->
        locker.withWriteLock {
            cache.unset(toUnset = listOf(element = key))
        }
    },
)

/**
 * Resolve each changed ID against the current source record, including after deletion
 * and recreation. Only the internal reloads are coalesced. Public flows stay independent.
 *
 * @return Creation, update and deletion subscriptions, in that order.
 */
internal fun <ObjectType, IdType, InputType> WriteCRUDRepo<ObjectType, IdType, InputType>.observeKeyChanges(
    scope: CoroutineScope,
    idGetter: (ObjectType) -> IdType,
    store: suspend (IdType, ObjectType) -> Unit,
    evict: suspend (IdType) -> Unit,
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
        ) { id ->
            val record = getById(id = id)
            if (record == null) evict(id) else store(id, record)
        }
    }

    val save: suspend (ObjectType) -> Unit = { record ->
        store(idGetter(record), record)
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
        deletedObjectsIdsFlow.observeWrites(
            scope = scope,
            apply = evict,
        ),
    )
}
