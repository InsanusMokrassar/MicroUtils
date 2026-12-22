package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.pagination.utils.getAllWithNextPaging
import kotlinx.coroutines.flow.Flow

/**
 * Read part of [KeyValuesRepo] for one-to-many key-value relationships.
 * Each key holds a list. Pages and counts include every occurrence, while key queries return each key once.
 *
 * @param Key The type used as the key in all search operations
 * @param Value The type of values associated with keys
 */
interface ReadKeyValuesRepo<Key, Value> : Repo {
    /**
     * Retrieves a paginated list of values associated with the given key.
     *
     * @param k The key to search for
     * @param pagination The pagination parameters
     * @param reversed Whether to reverse the order of results
     * @return A [PaginationResult] containing values associated with the key
     */
    suspend fun get(k: Key, pagination: Pagination, reversed: Boolean = false): PaginationResult<Value>
    
    /**
     * Retrieves a paginated list of keys.
     *
     * @param pagination The pagination parameters
     * @param reversed Whether to reverse the order of results
     * @return A [PaginationResult] containing keys
     */
    suspend fun keys(pagination: Pagination, reversed: Boolean = false): PaginationResult<Key>
    
    /**
     * Retrieves keys that have the specified value associated with them.
     *
     * @param v The value to search for
     * @param pagination The pagination parameters
     * @param reversed Whether to reverse the order of results
     * @return A [PaginationResult] containing keys associated with the value
     */
    suspend fun keys(v: Value, pagination: Pagination, reversed: Boolean = false): PaginationResult<Key>
    
    /**
     * Checks if the specified key exists in the repository.
     *
     * @param k The key to check
     * @return `true` if the key exists, `false` otherwise
     */
    suspend fun contains(k: Key): Boolean
    
    /**
     * Checks if the specified key-value pair exists in the repository.
     *
     * @param k The key to check
     * @param v The value to check
     * @return `true` if the key-value pair exists, `false` otherwise
     */
    suspend fun contains(k: Key, v: Value): Boolean
    
    /**
     * Returns the count of values associated with the specified key.
     *
     * @param k The key to count values for
     * @return The number of values associated with the key
     */
    suspend fun count(k: Key): Long
    
    /**
     * Returns the total count of key-value pairs in the repository.
     *
     * @return The total number of key-value pairs
     */
    suspend fun count(): Long

    suspend fun getAll(k: Key, reversed: Boolean = false): List<Value> {
        val results = getAllWithNextPaging { get(k, it) }
        return if (reversed) {
            results.reversed()
        } else {
            results
        }
    }

    /**
     * WARNING!!! THIS METHOD PROBABLY IS NOT EFFICIENT, USE WITH CAUTION
     */
    suspend fun getAll(reverseLists: Boolean = false): Map<Key, List<Value>> = mutableMapOf<Key, List<Value>>().also { map ->
        doWithPagination {
            keys(it).also { paginationResult ->
                paginationResult.results.forEach { k ->
                    map[k] = getAll(k, reverseLists)
                }
            }.nextPageIfNotEmpty()
        }
    }
}

/**
 * Type alias for [ReadKeyValuesRepo] emphasizing one-to-many relationships.
 */
typealias ReadOneToManyKeyValueRepo<Key,Value> = ReadKeyValuesRepo<Key, Value>

/**
 * Write part of [KeyValuesRepo] for one-to-many key-value relationships.
 * Provides methods for adding, removing, and clearing values associated with keys.
 *
 * @param Key The type used as the key in all write operations
 * @param Value The type of values associated with keys
 */
interface WriteKeyValuesRepo<Key, Value> : Repo {
    /**
     * Flow that emits when a new value is added to a key.
     */
    val onNewValue: Flow<Pair<Key, Value>>
    
    /**
     * Flow that emits when a value is removed from a key.
     */
    val onValueRemoved: Flow<Pair<Key, Value>>
    
    /**
     * Flow that emits when all data for a key is cleared.
     */
    val onDataCleared: Flow<Key>

    /**
     * Appends all supplied values in order, including repeated values and values already present at the key.
     *
     * @param toAdd A map of keys to lists of values to add
     */
    suspend fun add(toAdd: Map<Key, List<Value>>)

    /**
     * Removes all occurrences of the specified values and deletes keys left without values.
     *
     * @param toRemove A map of keys to lists of values to remove
     */
    suspend fun remove(toRemove: Map<Key, List<Value>>)

    /**
     * Removes every occurrence of [v] across all keys. Other values survive and empty keys disappear.
     *
     * @param v The value to remove
     */
    suspend fun removeWithValue(v: Value)

    /**
     * Fully clears all data associated with the specified key.
     *
     * @param k The key to clear
     */
    suspend fun clear(k: Key)
    
    /**
     * Clears every key containing [v], including all other values associated with each matching key.
     * Use [removeWithValue] to remove only the matching value.
     *
     * @param v The value that identifies keys to clear
     */
    suspend fun clearWithValue(v: Value)

    /**
     * Replaces each specified list in order, including repeated values. An empty list deletes the key.
     *
     * @param toSet A map of keys to lists of values to set
     */
    suspend fun set(toSet: Map<Key, List<Value>>) {
        toSet.keys.forEach { key ->
            clear(k = key)
        }
        add(
            toAdd = toSet.filterValues {
                it.isNotEmpty()
            }
        )
    }
}

/**
 * Type alias for [WriteKeyValuesRepo] emphasizing one-to-many relationships.
 */
typealias WriteOneToManyKeyValueRepo<Key,Value> = WriteKeyValuesRepo<Key, Value>

/**
 * Appends every list for a key in encounter order, including repeated entries in the batch.
 *
 * @param keysAndValues List of key to list-of-values pairs to add
 */
suspend inline fun <Key, Value, REPO : WriteKeyValuesRepo<Key, Value>> REPO.add(
    keysAndValues: List<Pair<Key, List<Value>>>
) = add(
    toAdd = keysAndValues.groupBy {
        it.first
    }.mapValues { (_, entries) ->
        entries.flatMap {
            it.second
        }
    }
)

/**
 * Appends all lists in order when the same key occurs more than once.
 *
 * @param keysAndValues Key to list-of-values pairs to add
 */
suspend inline fun <Key, Value, REPO : WriteKeyValuesRepo<Key, Value>> REPO.add(
    vararg keysAndValues: Pair<Key, List<Value>>
) = add(keysAndValues = keysAndValues.asList())

/**
 * Single-key overload of [WriteKeyValuesRepo.add] accepting a list of values.
 *
 * @param k Key to add values to
 * @param v List of values to add
 */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.add(
    k: Key, v: List<Value>
) = add(mapOf(k to v))

/**
 * Single-key vararg overload of [WriteKeyValuesRepo.add].
 *
 * @param k Key to add values to
 * @param v Values to add
 */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.add(
    k: Key, vararg v: Value
) = add(k, v.toList())

/**
 * List-of-pairs overload of [WriteKeyValuesRepo.set].
 *
 * @param keysAndValues List of key to list-of-values pairs to set
 */
suspend inline fun <Key, Value, REPO : WriteKeyValuesRepo<Key, Value>> REPO.set(
    keysAndValues: List<Pair<Key, List<Value>>>
) = set(keysAndValues.toMap())

/**
 * Vararg overload of [WriteKeyValuesRepo.set].
 *
 * @param keysAndValues Key to list-of-values pairs to set
 */
suspend inline fun <Key, Value, REPO : WriteKeyValuesRepo<Key, Value>> REPO.set(
    vararg keysAndValues: Pair<Key, List<Value>>
) = set(keysAndValues.toMap())

/**
 * Single-key overload of [WriteKeyValuesRepo.set] accepting a list of values.
 *
 * @param k Key to set values for
 * @param v List of values to set
 */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.set(
    k: Key, v: List<Value>
) = set(mapOf(k to v))

/**
 * Single-key vararg overload of [WriteKeyValuesRepo.set].
 *
 * @param k Key to set values for
 * @param v Values to set
 */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.set(
    k: Key, vararg v: Value
) = set(k, v.toList())

/**
 * Full one-to-many key-values repository combining read and write capabilities.
 * Provides default implementations for [clearWithValue], [removeWithValue], and [set].
 *
 * @param Key The type used as the key in all operations
 * @param Value The type of values associated with keys
 */
interface KeyValuesRepo<Key, Value> : ReadKeyValuesRepo<Key, Value>, WriteKeyValuesRepo<Key, Value> {
    /** Clear whole matching keys, revisiting the same page as the result set shrinks. */
    override suspend fun clearWithValue(v: Value) {
        doWithPagination {
            val keysResult = keys(
                v = v,
                pagination = it
            )
            keysResult.results.forEach { key ->
                clear(k = key)
            }

            keysResult.currentPageIfNotEmpty()
        }
    }
    suspend override fun removeWithValue(v: Value) {
        val toRemove = mutableMapOf<Key, List<Value>>()

        doForAllWithNextPaging {
            keys(it).also {
                it.results.forEach {
                    if (contains(it, v)) {
                        toRemove[it] = listOf(v)
                    }
                }
            }
        }

        remove(toRemove)
    }

    /** Compare complete lists so a change in order or the number of equal values triggers replacement. */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        super<WriteKeyValuesRepo>.set(
            toSet = toSet.filter { (key, values) ->
                if (values.isEmpty()) contains(k = key) else getAll(k = key) != values
            }
        )
    }
}
typealias OneToManyKeyValueRepo<Key,Value> = KeyValuesRepo<Key, Value>

/**
 * Delegate-based implementation of [KeyValuesRepo] that composes separate read and write delegates.
 *
 * @param Key The type of keys in the repository
 * @param Value The type of values associated with keys
 * @param readDelegate Delegate providing all [ReadKeyValuesRepo] operations
 * @param writeDelegate Delegate providing all [WriteKeyValuesRepo] operations
 */
class DelegateBasedKeyValuesRepo<Key, Value>(
    readDelegate: ReadKeyValuesRepo<Key, Value>,
    writeDelegate: WriteKeyValuesRepo<Key, Value>
) : KeyValuesRepo<Key, Value>,
    ReadKeyValuesRepo<Key, Value> by readDelegate,
    WriteKeyValuesRepo<Key, Value> by writeDelegate

/**
 * Removes values from every list supplied for the same key in a batch.
 *
 * @param keysAndValues List of key to list-of-values pairs to remove
 */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.remove(
    keysAndValues: List<Pair<Key, List<Value>>>
) = remove(
    toRemove = keysAndValues.groupBy {
        it.first
    }.mapValues { (_, entries) ->
        entries.flatMap {
            it.second
        }
    }
)

/**
 * Removes values from all supplied lists, including entries with repeated keys.
 *
 * @param keysAndValues Key to list-of-values pairs to remove
 */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.remove(
    vararg keysAndValues: Pair<Key, List<Value>>
) = remove(keysAndValues = keysAndValues.asList())

/**
 * Single-key overload of [WriteKeyValuesRepo.remove] accepting a list of values.
 *
 * @param k Key to remove values from
 * @param v List of values to remove
 */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.remove(
    k: Key,
    v: List<Value>
) = remove(mapOf(k to v))

/**
 * Single-key vararg overload of [WriteKeyValuesRepo.remove].
 *
 * @param k Key to remove values from
 * @param v Values to remove
 */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.remove(
    k: Key,
    vararg v: Value
) = remove(k, v.toList())
