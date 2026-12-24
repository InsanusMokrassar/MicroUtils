package dev.inmo.micro_utils.repos.transforms.kv

import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.subscribeBatches
import dev.inmo.micro_utils.coroutines.withBatchWrite
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.utils.doAllWithCurrentPaging
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch

/**
 * Drain each source even when a subscriber reads a page and waits for the publishing writer.
 * Keep the original order and duplicates within each source. Pending batches belong to the
 * downstream collector, so cancelling it also stops every subscription.
 */
private fun <T> batchedNotifications(vararg sources: Flow<T>): Flow<T> = flow {
    coroutineScope {
        val batches = Channel<List<T>>()
        // Attach hot sources before the collector suspends, including on the first write.
        launch(start = CoroutineStart.UNDISPATCHED) {
            for (source in sources) {
                source.subscribeBatches(scope = this) { batch ->
                    batches.send(element = batch)
                }
            }
        }.invokeOnCompletion {
            batches.close(cause = it)
        }

        // Flow emissions must stay in the collecting coroutine.
        for (batch in batches) {
            for (event in batch) {
                emit(value = event)
            }
        }
    }
}

/**
 * Treats each list in [original] as one value. Assignments replace complete lists.
 * Passing an empty list to [set] deletes the corresponding key. Subsequent calls to
 * [get] return `null` and [contains] returns `false` for that key.
 *
 * Change notifications rebuild the current list from individual element events.
 * Each subscriber buffers pending events without a size limit so it can safely read a page
 * while the adapter is still publishing changes.
 * Value pages and scans hold a global read permit across the separate delegate calls.
 * Changes made directly through the underlying repository bypass this coordination.
 *
 * @param original Repository that owns the lists and publishes changes to them.
 */
open class KeyValueFromKeyValuesRepo<Key, Value>(
    private val original: KeyValuesRepo<Key, Value>
) : KeyValueRepo<Key, List<Value>>, ReadKeyValueFromKeyValuesRepo<Key, Value>(original) {
    /** Prevents writes during multi-call page assembly and bulk deletion. */
    private val locker = SmartKeyRWLocker<Int>()

    /** Resolves a page while its keys remain stable against this adapter's writers. */
    override suspend fun values(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<List<Value>> = locker.withReadAcquire {
        super.values(
            pagination = pagination,
            reversed = reversed
        )
    }

    /** Scans matching keys while holding a single permit for the entire scan. */
    override suspend fun keys(
        v: List<Value>,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = locker.withReadAcquire {
        super<ReadKeyValueFromKeyValuesRepo>.keys(
            v = v,
            pagination = pagination,
            reversed = reversed
        )
    }

    /**
     * Merges addition and removal events and rereads the affected list for each event.
     * Missing keys are skipped. A batch can produce several events with the same final list.
     */
    override val onNewValue: Flow<Pair<Key, List<Value>>> = batchedNotifications(
        original.onNewValue,
        original.onValueRemoved,
    ).mapNotNull {
        it.first to (get(it.first) ?: return@mapNotNull null)
    }

    /** Emit each whole-key clear, including clears during a list replacement. */
    override val onValueRemoved: Flow<Key> = batchedNotifications(original.onDataCleared)

    /** Clears the requested lists under one write lock, even for repeated keys. */
    override suspend fun unset(toUnset: List<Key>) {
        locker.withBatchWrite(keys = toUnset) {
            toUnset.forEach {
                original.clear(k = it)
            }
        }
    }

    /** Keeps writers from replacing a matched list between the scan and the clear. */
    override suspend fun unsetWithValues(toUnset: List<List<Value>>) {
        locker.withWriteLock {
            toUnset.forEach { values ->
                doAllWithCurrentPaging { page ->
                    super<ReadKeyValueFromKeyValuesRepo>.keys(
                        v = values,
                        pagination = page,
                        reversed = false
                    ).also { matches ->
                        matches.results.forEach {
                            original.clear(k = it)
                        }
                    }
                }
            }
        }
    }

    /** Prevents writers through this adapter from extending a clear in progress. */
    override suspend fun clear() {
        locker.withWriteLock {
            doAllWithCurrentPaging { page ->
                original.keys(pagination = page).also { keys ->
                    keys.results.forEach {
                        original.clear(k = it)
                    }
                }
            }
        }
    }

    /** Replaces one list under a stripe lock or multiple lists under the global lock. */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        locker.withBatchWrite(keys = toSet.keys) {
            original.set(toSet = toSet)
        }
    }
}
