package dev.inmo.micro_utils.repos.transforms.kv

import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.batchedNotifications
import dev.inmo.micro_utils.coroutines.withBatchWrite
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.utils.doAllWithCurrentPaging
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.transform

/**
 * Treats each list in [original] as one value. Assignments keep only the first copy of each value.
 * Passing an empty list to [set] deletes the corresponding key. Subsequent calls to
 * [get] return `null` and [contains] returns `false` for that key.
 *
 * When [original] supplies [KeyValuesRepo.onListsChanged], each assignment reports its
 * own stored list once, even if another write has already replaced it. Older sources
 * fall back to rereading the current list for each occurrence. They can report repeated
 * assignments and intermediate clears during a replacement.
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

    /** Preserve equal assignments and the stored order of distinct elements in each list. */
    override val onNewValue: Flow<Pair<Key, List<Value>>> = original.onListAssigned?.let {
        batchedNotifications(it)
    } ?: batchedNotifications(
        original.onNewValue,
        original.onValueRemoved,
    ).mapNotNull {
        it.first to (get(it.first) ?: return@mapNotNull null)
    }

    /** A completed replacement only removes the key if no list survives the operation. */
    override val onValueRemoved: Flow<Key> = original.onListsChanged?.let {
        batchedNotifications(it).transform { lists ->
            for ((key, values) in lists) {
                if (values == null) emit(value = key)
            }
        }
    } ?: batchedNotifications(original.onDataCleared)

    /** Clear each existing key once, including on sources that signal clears of missing keys. */
    override suspend fun unset(toUnset: List<Key>) {
        locker.withBatchWrite(keys = toUnset) {
            for (key in toUnset.distinct()) {
                if (original.contains(k = key)) original.clear(k = key)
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
