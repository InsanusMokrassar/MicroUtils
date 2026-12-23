package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.pagination.utils.getAllWithNextPaging
import kotlinx.coroutines.flow.Flow

/**
 * Reads an ordered list of values per key. Equal values occupy separate positions.
 * Value pages and counts include every occurrence. Key pages include each matching key once.
 *
 * Implementations must apply filtering and reversal before slicing a page. Preserve the
 * requested page number and size even for an empty result. [PaginationResult.objectsNumber]
 * counts all items in the selected sequence before paging.
 *
 * @param Key Identifies a list.
 * @param Value Type of each individual list element.
 */
interface ReadKeyValuesRepo<Key, Value> : Repo {
    /**
     * Returns a page of the list at [k] in stored order. If [reversed] is true, reverse the
     * whole list before applying [pagination].
     *
     * @return A page with the full list length as its total, or an empty page with total zero
     * for a missing key.
     */
    suspend fun get(k: Key, pagination: Pagination, reversed: Boolean = false): PaginationResult<Value>
    
    /**
     * Returns a page of distinct keys in repository order, or its reverse when [reversed] is true.
     *
     * @return A page whose total is the number of keys across all pages.
     */
    suspend fun keys(pagination: Pagination, reversed: Boolean = false): PaginationResult<Key>
    
    /**
     * Selects keys whose list contains [v] at least once. Each matching key contributes
     * one result regardless of the number of occurrences. Apply [reversed] to the matching
     * keys before [pagination].
     *
     * @return A page whose total is the number of distinct matching keys.
     */
    suspend fun keys(v: Value, pagination: Pagination, reversed: Boolean = false): PaginationResult<Key>
    
    /** Returns whether [k] is present. Removing its last value must make this return `false`. */
    suspend fun contains(k: Key): Boolean
    
    /** Returns whether the list at [k] contains at least one occurrence of [v]. */
    suspend fun contains(k: Key, v: Value): Boolean
    
    /** Returns the length of the list at [k], including duplicates, or zero for a missing key. */
    suspend fun count(k: Key): Long
    
    /**
     * Returns the sum of all list lengths, including repeated values. To count distinct keys,
     * use [PaginationResult.objectsNumber] from an unfiltered call to [keys].
     */
    suspend fun count(): Long

    /**
     * Returns the entire list at [k], or an empty list for a missing key. The default collects
     * successive value pages and reverses the combined list if [reversed] is true.
     */
    suspend fun getAll(k: Key, reversed: Boolean = false): List<Value> {
        val results = getAllWithNextPaging { get(k, it) }
        return if (reversed) {
            results.reversed()
        } else {
            results
        }
    }

    /**
     * Returns the complete list for each key. [reverseLists] reverses the values within
     * each list. The default scans key pages and loads each list separately, so concurrent
     * changes can be visible between reads.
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
 * Writes ordered lists. Implementations must preserve duplicates and the order of surviving
 * values. Removing the last value deletes the key. An empty append leaves the key unchanged,
 * while an empty replacement deletes it.
 *
 * Publish additions, individual removals and whole-key clears through the corresponding
 * flows. Clearing or replacing a list may produce several notifications for one key.
 * Consumers that need the resulting list should read it again after a change.
 *
 * @param Key Identifies the list to change.
 * @param Value Type of each element appended, replaced or removed.
 */
interface WriteKeyValuesRepo<Key, Value> : Repo {
    /** Emits each added occurrence with its key. Equal elements can produce identical events. */
    val onNewValue: Flow<Pair<Key, Value>>
    
    /**
     * Reports each occurrence deleted by [remove] or [removeWithValue], including duplicates.
     * For whole-list clears, observe [onDataCleared] as well.
     */
    val onValueRemoved: Flow<Pair<Key, Value>>
    
    /**
     * Reports the key when a list is cleared. A replacement may clear the old list before
     * adding the new one, so the key may already exist again when the event is collected.
     */
    val onDataCleared: Flow<Key>

    /**
     * Appends each list in [toAdd] to its key in the supplied order, keeping all duplicates.
     * Create a missing key only for a nonempty list. Publish each appended occurrence through
     * [onNewValue].
     */
    suspend fun add(toAdd: Map<Key, List<Value>>)

    /**
     * For each key in [toRemove], delete every occurrence of any listed value. The remaining
     * values keep their order and multiplicity. Drop keys left with no values. Ignore absent
     * keys and values and report only actual removals through [onValueRemoved].
     */
    suspend fun remove(toRemove: Map<Key, List<Value>>)

    /**
     * Removes every occurrence of [v] across all keys. Keep all other values in order and
     * delete only keys left empty. Use [clearWithValue] to delete matching lists in full.
     */
    suspend fun removeWithValue(v: Value)

    /**
     * Deletes [k] together with all its values and reports the cleared key through [onDataCleared].
     * A clear event alone does not establish whether the key held values before the call.
     */
    suspend fun clear(k: Key)
    
    /**
     * Deletes every key whose list contains [v], including all other values of those keys.
     * For a key holding `[x, y, x]`, clearing by `x` deletes the key. Calling [removeWithValue]
     * with `x` instead leaves `[y]`.
     */
    suspend fun clearWithValue(v: Value)

    /**
     * Replaces each specified list in full, preserving order and duplicate counts. An empty
     * list deletes its key. Keys omitted from [toSet] retain their values.
     *
     * The default clears the specified keys before adding the nonempty lists. If the add
     * fails, those keys may already have been cleared. Atomic replacement depends on the store.
     */
    suspend fun set(toSet: Map<Key, List<Value>>) {
        toSet.keys.forEach { key -> clear(key) }
        add(toSet.filterValues { it.isNotEmpty() })
    }
}

/**
 * Type alias for [WriteKeyValuesRepo] emphasizing one-to-many relationships.
 */
typealias WriteOneToManyKeyValueRepo<Key,Value> = WriteKeyValuesRepo<Key, Value>

/** Appends every list in [keysAndValues], concatenating lists for a repeated key in input order. */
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

/** Groups [keysAndValues] by key and appends all their lists in argument order, including duplicates. */
suspend inline fun <Key, Value, REPO : WriteKeyValuesRepo<Key, Value>> REPO.add(
    vararg keysAndValues: Pair<Key, List<Value>>
) = add(keysAndValues.asList())

/** Appends [v] to [k] in list order. An empty list has no effect. */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.add(
    k: Key, v: List<Value>
) = add(mapOf(k to v))

/** Appends all occurrences in [v] to [k] in argument order. */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.add(
    k: Key, vararg v: Value
) = add(k, v.toList())

/** Replaces lists from [keysAndValues]. For repeated keys the last list wins, even if it is empty. */
suspend inline fun <Key, Value, REPO : WriteKeyValuesRepo<Key, Value>> REPO.set(
    keysAndValues: List<Pair<Key, List<Value>>>
) = set(keysAndValues.toMap())

/** Replaces lists from [keysAndValues], using only the last list supplied for each key. */
suspend inline fun <Key, Value, REPO : WriteKeyValuesRepo<Key, Value>> REPO.set(
    vararg keysAndValues: Pair<Key, List<Value>>
) = set(keysAndValues.toMap())

/** Replaces the list at [k] with [v], deleting the key when the list is empty. */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.set(
    k: Key, v: List<Value>
) = set(mapOf(k to v))

/** Replaces the list at [k] with [v] in argument order. Supplying no values deletes the key. */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.set(
    k: Key, vararg v: Value
) = set(k, v.toList())

/**
 * Reads and writes the same ordered lists. After a successful change, list contents,
 * membership tests, counts and pages must agree. The default bulk operations read the
 * current data and perform separate writes, so callers cannot assume a single transaction.
 */
interface KeyValuesRepo<Key, Value> : ReadKeyValuesRepo<Key, Value>, WriteKeyValuesRepo<Key, Value> {
    /**
     * Clears each key containing [v] with all its values. The default rereads the same
     * filtered page after clearing its keys so subsequent matches cannot be skipped.
     */
    override suspend fun clearWithValue(v: Value) {
        doWithPagination {
            val keysResult = keys(v, it)

            keysResult.results.forEach { key ->
                clear(k = key)
            }

            keysResult.currentPageIfNotEmpty()
        }
    }
    /**
     * Removes only occurrences of [v]. The default scans key pages, collects matching keys
     * using [contains] and sends a single batch to [remove] after the scan.
     */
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

    /**
     * Replaces the specified lists and deletes keys assigned empty lists. The default
     * compares complete lists, including order and repetitions, and passes only changes
     * to the clear-and-add implementation in [WriteKeyValuesRepo.set].
     */
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        super<WriteKeyValuesRepo>.set(
            toSet = toSet.filter { (key, values) ->
                if (values.isEmpty()) contains(k = key) else getAll(k = key) != values
            }
        )
    }
}
/** Alternative name for [KeyValuesRepo]. */
typealias OneToManyKeyValueRepo<Key,Value> = KeyValuesRepo<Key, Value>

/**
 * Forwards reads to [readDelegate] and writes and change notifications to [writeDelegate].
 * The write delegate supplies its own bulk operations. Both delegates must use the same
 * lists and agree on key identity and value order.
 *
 * @param readDelegate Supplies lists, key pages, membership tests and counts.
 * @param writeDelegate Changes lists and publishes the corresponding events.
 */
class DelegateBasedKeyValuesRepo<Key, Value>(
    readDelegate: ReadKeyValuesRepo<Key, Value>,
    writeDelegate: WriteKeyValuesRepo<Key, Value>
) : KeyValuesRepo<Key, Value>,
    ReadKeyValuesRepo<Key, Value> by readDelegate,
    WriteKeyValuesRepo<Key, Value> by writeDelegate

/** Combines all lists for each key in [keysAndValues] and removes every matching occurrence. */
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

/** Removes all occurrences requested by any pair in [keysAndValues], including repeated keys. */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.remove(
    vararg keysAndValues: Pair<Key, List<Value>>
) = remove(keysAndValues.asList())

/** Removes every occurrence of any value in [v] from the list at [k]. */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.remove(
    k: Key,
    v: List<Value>
) = remove(mapOf(k to v))

/** Removes all occurrences of the supplied values [v] from [k], deleting the key if it becomes empty. */
suspend inline fun <Key, Value> WriteKeyValuesRepo<Key, Value>.remove(
    k: Key,
    vararg v: Value
) = remove(k, v.toList())
