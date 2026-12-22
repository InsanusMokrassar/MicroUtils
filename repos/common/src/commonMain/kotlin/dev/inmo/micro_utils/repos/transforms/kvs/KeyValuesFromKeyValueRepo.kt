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
 * Full read-write adapter that exposes a [KeyValueRepo] storing iterables as a [KeyValuesRepo].
 * Extends [ReadKeyValuesFromKeyValueRepo] with write operations: add, remove, clear.
 * Emits [onNewValue] and [onValueRemoved] for individual value changes; [onDataCleared] mirrors [KeyValueRepo.onValueRemoved].
 *
 * @param Key The type of keys
 * @param Value The type of individual values within each iterable
 * @param ValuesIterable The iterable type storing multiple values per key
 * @param original The underlying [KeyValueRepo] mapping keys to iterables of values
 * @param listToValuesIterable Converter from [List] of values to [ValuesIterable] used when persisting changes
 */
open class KeyValuesFromKeyValueRepo<Key, Value, ValuesIterable : Iterable<Value>>(
    private val original: KeyValueRepo<Key, ValuesIterable>,
    private val listToValuesIterable: suspend (List<Value>) -> ValuesIterable
) : KeyValuesRepo<Key, Value>, ReadKeyValuesFromKeyValueRepo<Key, Value, ValuesIterable>(original) {
    private val _onNewValue = MutableSharedFlow<Pair<Key, Value>>()
    private val _onValueRemoved = MutableSharedFlow<Pair<Key, Value>>()
    override val onNewValue: Flow<Pair<Key, Value>> = _onNewValue.asSharedFlow()
    override val onValueRemoved: Flow<Pair<Key, Value>> = _onValueRemoved.asSharedFlow()
    override val onDataCleared: Flow<Key> = original.onValueRemoved

    /** Scan the underlying keys, including when all stored collections are empty. */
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

    override suspend fun clear(k: Key) {
        original.unset(k)
    }

    /** Emit only the pairs that actually existed before the successful update. */
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        val removed = mutableListOf<Pair<Key, Value>>()
        original.set(
            toSet = toRemove.mapNotNull { (k, removing) ->
                val exists = original.get(k = k) ?: return@mapNotNull null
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

    /** Append the full list and report occurrences retained by the backing collection, including repeats for lists. */
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        val added = mutableListOf<Pair<Key, Value>>()
        original.set(
            toSet = toAdd.mapNotNull { (k, adding) ->
                if (adding.isEmpty()) return@mapNotNull null
                val previous = original.get(k = k)?.toList().orEmpty()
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
