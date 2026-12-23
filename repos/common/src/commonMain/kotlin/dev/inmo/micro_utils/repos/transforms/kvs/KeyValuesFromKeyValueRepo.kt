package dev.inmo.micro_utils.repos.transforms.kvs

import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.set
import dev.inmo.micro_utils.repos.unset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.js.JsName
import kotlin.jvm.JvmName

/**
 * Updates each list by reading its iterable from [original], building a new list and
 * writing back the converted collection. These calls are separate. Concurrent writers
 * to the same key can overwrite each other's changes. Replacement uses the default
 * [KeyValuesRepo.set] sequence of comparison, clearing and appending.
 *
 * @param original Repository holding one collection per key.
 * @param listToValuesIterable Converts a complete list for storage. Preserve order and
 * duplicates for list semantics. The append logic assumes the existing elements remain
 * an unchanged prefix of the converted iterable.
 */
open class KeyValuesFromKeyValueRepo<Key, Value, ValuesIterable : Iterable<Value>>(
    private val original: KeyValueRepo<Key, ValuesIterable>,
    private val listToValuesIterable: suspend (List<Value>) -> ValuesIterable
) : KeyValuesRepo<Key, Value>, ReadKeyValuesFromKeyValueRepo<Key, Value, ValuesIterable>(original) {
    /** Publishes newly stored elements to current collectors without replay. */
    private val _onNewValue = MutableSharedFlow<Pair<Key, Value>>()
    /** Publishes individual removals from this adapter without replay. */
    private val _onValueRemoved = MutableSharedFlow<Pair<Key, Value>>()
    /** Reports the appended elements detected by this adapter after conversion and storage. */
    override val onNewValue: Flow<Pair<Key, Value>> = _onNewValue.asSharedFlow()
    /** Reports matching occurrences found by [remove], including removals requested by [removeWithValue]. */
    override val onValueRemoved: Flow<Pair<Key, Value>> = _onValueRemoved.asSharedFlow()
    /** Forwards key deletions from [original], including those performed outside this adapter. */
    override val onDataCleared: Flow<Key> = original.onValueRemoved

    /**
     * Collects matching keys before deleting any entries so that pagination stays stable.
     * Unsets those keys in one batch, discarding their entire collections.
     */
    override suspend fun clearWithValue(v: Value) {
        val keys = mutableSetOf<Key>()

        doForAllWithNextPaging {
            original.keys(it).also {
                it.results.forEach {
                    if (contains(it, v)) {
                        keys.add(it)
                    }
                }
            }
        }

        original.unset(keys.toList())
    }

    /** Deletes the backing entry at [k]. Its removal event reaches [onDataCleared]. */
    override suspend fun clear(k: Key) {
        original.unset(k)
    }

    /**
     * Partitions each stored iterable into matches and survivors. Unsets empty entries
     * during the scan, writes the surviving lists in a batch and then reports each match.
     * A missing value produces no removal event.
     */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        val removed = mutableListOf<Pair<Key, Value>>()
        original.set(
            toRemove.mapNotNull { (k, removing) ->
                val exists = original.get(k) ?: return@mapNotNull null
                val (matching, remaining) = exists.partition {
                    it in removing
                }
                if (matching.isEmpty()) return@mapNotNull null
                matching.mapTo(destination = removed) {
                    k to it
                }
                if (remaining.isEmpty()) {
                    original.unset(k)
                    return@mapNotNull null
                }
                k to listToValuesIterable(remaining)
            }.toMap()
        )
        removed.forEach {
            _onValueRemoved.emit(value = it)
        }
    }

    /** Scans all collections for [v] and passes the matching keys to [remove] in one batch. */
    override suspend fun removeWithValue(v: Value) {
        val toRemove = mutableMapOf<Key, List<Value>>()

        doForAllWithNextPaging {
            original.keys(it).also {
                it.results.forEach {
                    val data = original.get(it) ?: return@forEach

                    if (v in data) {
                        toRemove[it] = listOf(v)
                    }
                }
            }
        }

        remove(toRemove)
    }

    /**
     * Concatenates each nonempty addition with the existing list and converts the result
     * for storage. Only the suffix beyond the old length counts as newly added. Entries
     * without a new suffix are skipped. Events follow the batch write.
     */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        val added = mutableListOf<Pair<Key, Value>>()
        original.set(
            toAdd.mapNotNull { (k, adding) ->
                if (adding.isEmpty()) return@mapNotNull null
                val previous = original.get(k)?.toList().orEmpty()
                val stored = listToValuesIterable(previous + adding)
                val appended = stored.drop(n = previous.size)
                if (appended.isEmpty()) return@mapNotNull null
                appended.mapTo(destination = added) {
                    k to it
                }
                k to stored
            }.toMap()
        )
        added.forEach {
            _onNewValue.emit(value = it)
        }
    }

}
