package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.doAllWithCurrentPaging
import dev.inmo.micro_utils.pagination.utils.getAllByWithNextPaging
import dev.inmo.micro_utils.pagination.utils.getAllWithNextPaging
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.pagination.maxPagePagination
import kotlinx.coroutines.flow.Flow

/**
 * Reads at most one value per key. Implementations must use the same key order for [keys]
 * and [values] on unchanged data. Use ascending key order by default where the store
 * supports it. Apply filters and any reversal to the whole sequence before selecting a page.
 *
 * Every page retains the requested number and size. [PaginationResult.objectsNumber] counts
 * all matching entries, including when the page itself is empty.
 *
 * @param Key Uniquely identifies an entry.
 * @param Value Stored value, which may be shared by several keys.
 */
interface ReadKeyValueRepo<Key, Value> : Repo {
    /**
     * Returns the value at [k], or `null` for a missing key. If [Value] allows `null`, use
     * [contains] to distinguish a stored null from an absent entry.
     */
    suspend fun get(k: Key): Value?

    /**
     * Returns the values for the page of [keys] selected by [pagination] and [reversed].
     * Equal values belonging to different keys occupy separate positions.
     */
    suspend fun values(pagination: Pagination, reversed: Boolean = false): PaginationResult<Value>

    /**
     * Returns each key once, reversing the full key order before applying [pagination] when
     * [reversed] is true.
     */
    suspend fun keys(pagination: Pagination, reversed: Boolean = false): PaginationResult<Key>

    /**
     * Returns only keys whose value equals [v]. Passing `null` selects entries with a stored null.
     * The default scans all keys and reads each value before applying [reversed] and [pagination].
     * Implementations can use an index to avoid the full scan.
     *
     * @return A page whose total counts only matching keys.
     */
    suspend fun keys(v: Value, pagination: Pagination, reversed: Boolean = false): PaginationResult<Key> {
        return getAllWithNextPaging {
            keys(it)
        }.filter {
            get(it) == v
        }.paginate(pagination, reversed)
    }

    /** Returns whether [key] exists, including an entry with a stored `null` value. */
    suspend fun contains(key: Key): Boolean

    /**
     * Returns the complete mapping. The default reads key pages and skips
     * keys for which [get] returns `null`. Implementations supporting stored nulls must override
     * this method to include those entries.
     */
    suspend fun getAll(): Map<Key, Value> = getAllByWithNextPaging(maxPagePagination()) {
        keys(it).let {
            it.changeResultsUnchecked(
                it.results.mapNotNull {
                    it to (get(it) ?: return@mapNotNull null)
                }
            )
        }
    }.toMap()

    /** Returns the number of stored keys, counting different keys with equal values separately. */
    suspend fun count(): Long
}
/** Alternative name for [ReadKeyValueRepo]. */
typealias ReadStandardKeyValueRepo<Key,Value> = ReadKeyValueRepo<Key, Value>

/**
 * Assigns one value per key. A write replaces any previous value for that key. Implementations
 * must report assignments through [onNewValue] and deleted keys through [onValueRemoved].
 * Operations on a subset of keys must leave unrelated entries intact.
 *
 * @param Key Identifies the entry to change.
 * @param Value Value stored for that key.
 */
interface WriteKeyValueRepo<Key, Value> : Repo {
    /** Emits the key and stored value for each successful assignment, including replacements. */
    val onNewValue: Flow<Pair<Key, Value>>

    /**
     * Emits each key actually removed. Replacing its value is an assignment, and removing
     * an absent key produces no event.
     */
    val onValueRemoved: Flow<Key>

    /** Inserts or replaces each entry in [toSet] and reports the stored pairs through [onNewValue]. */
    suspend fun set(toSet: Map<Key, Value>)
    /**
     * Removes the keys in [toUnset]. Ignore missing keys and report each deleted key once
     * through [onValueRemoved], even if the request repeats it.
     */
    suspend fun unset(toUnset: List<Key>)
    /**
     * Removes every entry whose value occurs in [toUnset]. Report every deleted key through
     * [onValueRemoved], including all keys that shared the same value.
     */
    suspend fun unsetWithValues(toUnset: List<Value>)
}
/** Alternative name for [WriteKeyValueRepo]. */
typealias WriteStandardKeyValueRepo<Key,Value> = WriteKeyValueRepo<Key, Value>

/** Assigns [toSet] in one call to [WriteKeyValueRepo.set]. The last pair for each key wins. */
suspend inline fun <Key, Value> WriteKeyValueRepo<Key, Value>.set(
    vararg toSet: Pair<Key, Value>
) = set(toSet.toMap())

/** Converts [toSet] to one assignment per key, keeping the last value for a repeated key. */
suspend inline fun <Key, Value> WriteKeyValueRepo<Key, Value>.set(
    toSet: List<Pair<Key, Value>>
) = set(toSet.toMap())

/**
 * Single-entry overload of [WriteKeyValueRepo.set].
 *
 * @param k Key to set
 * @param v Value to associate with [k]
 */
suspend inline fun <Key, Value> WriteKeyValueRepo<Key, Value>.set(
    k: Key, v: Value
) = set(k to v)

/**
 * Vararg overload of [WriteKeyValueRepo.unset].
 *
 * @param k Keys to remove
 */
suspend inline fun <Key, Value> WriteKeyValueRepo<Key, Value>.unset(
    vararg k: Key
) = unset(k.toList())

/**
 * Vararg overload of [WriteKeyValueRepo.unsetWithValues].
 *
 * @param v Values whose associated keys should be removed
 */
suspend inline fun <Key, Value> WriteKeyValueRepo<Key, Value>.unsetWithValues(
    vararg v: Value
) = unsetWithValues(v.toList())

/**
 * Reads and writes a single mapping. After [set], queries must reflect the new assignments.
 * After [unset], [unsetWithValues] or [clear], deleted keys must disappear from lookups,
 * pages and counts. The default bulk operations rely on reads reflecting previous removals.
 */
interface KeyValueRepo<Key, Value> : ReadKeyValueRepo<Key, Value>, WriteKeyValueRepo<Key, Value> {
    /**
     * Removes all entries with values in [toUnset]. For each value the default repeatedly
     * reads the same page of matching keys and calls [unset] as later matches move into it.
     */
    override suspend fun unsetWithValues(toUnset: List<Value>) = toUnset.forEach { v ->
        doAllWithCurrentPaging {
            keys(v, it).also {
                unset(it.results)
            }
        }
    }

    /**
     * Removes all entries and reports their keys through [onValueRemoved]. The default
     * rechecks [count] and removes the first page of keys until the repository is empty.
     */
    suspend fun clear() {
        var count: Int
        do {
            count = count().takeIf { it < Int.MAX_VALUE } ?.toInt() ?: Int.MAX_VALUE
            keys(FirstPagePagination(count)).also { unset(it.results) }
        } while(count > 0)
    }
}
/** Alternative name for [KeyValueRepo]. */
typealias StandardKeyValueRepo<Key,Value> = KeyValueRepo<Key, Value>

/**
 * Routes queries to [readDelegate] and mutations and change flows to [writeDelegate].
 * The inherited [clear] reads keys from one delegate and removes them through the other.
 * Both delegates must see the same entries for that loop to make progress.
 *
 * @param readDelegate Supplies lookups, pages and counts.
 * @param writeDelegate Performs assignments and removals and publishes changes.
 */
class DelegateBasedKeyValueRepo<Key, Value>(
    readDelegate: ReadKeyValueRepo<Key, Value>,
    writeDelegate: WriteKeyValueRepo<Key, Value>
) : KeyValueRepo<Key, Value>,
    ReadKeyValueRepo<Key, Value> by readDelegate,
    WriteKeyValueRepo<Key, Value> by writeDelegate
