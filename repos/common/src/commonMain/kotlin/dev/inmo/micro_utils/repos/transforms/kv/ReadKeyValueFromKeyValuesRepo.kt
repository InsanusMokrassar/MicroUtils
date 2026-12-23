package dev.inmo.micro_utils.repos.transforms.kv

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.changeResults
import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import dev.inmo.micro_utils.repos.transforms.kvs.ReadKeyValuesFromKeyValueRepo

/**
 * Exposes each complete list in [original] as a single value. Counts and page boundaries
 * refer to distinct keys. Reversing a page changes key order and leaves each list intact.
 *
 * @param original Source of keys and ordered lists, including repeated elements.
 */
open class ReadKeyValueFromKeyValuesRepo<Key, Value>(
    private val original: ReadKeyValuesRepo<Key, Value>
) : ReadKeyValueRepo<Key, List<Value>> {
    /**
     * Loads the complete list at [k]. For an empty result, checks key membership to distinguish
     * a missing key (`null`) from an explicitly stored empty list.
     */
    override suspend fun get(k: Key): List<Value>? = original.getAll(k).takeIf {
        it.isNotEmpty() || original.contains(k = k)
    }

    /**
     * Pages the keys first and resolves each selected key to a list. The page conversion
     * requires one list per key.
     *
     * @throws IllegalArgumentException if a key disappears between paging and lookup and
     * the number of results changes.
     */
    override suspend fun values(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<List<Value>> {
        val keys = keys(pagination, reversed)
        return keys.changeResults(
            keys.results.mapNotNull {
                get(it)
            }
        )
    }

    /** Uses the delegate's distinct-key pages directly. */
    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<Key> {
        return original.keys(pagination, reversed)
    }

    /** Reads the total from a one-key page so repeated values cannot inflate the count. */
    override suspend fun count(): Long = original.keys(FirstPagePagination(1)).objectsNumber

    /** Uses the delegate's membership check without loading the list. */
    override suspend fun contains(key: Key): Boolean {
        return original.contains(key)
    }

    /** Returns the delegate's map with each list in its stored order. */
    override suspend fun getAll(): Map<Key, List<Value>> = original.getAll()

    /**
     * Scans keys and compares whole lists with [v], including order and duplicate counts.
     * Reverses and pages the matching keys only after filtering.
     */
    override suspend fun keys(v: List<Value>, pagination: Pagination, reversed: Boolean): PaginationResult<Key> {
        val keys = mutableSetOf<Key>()

        doForAllWithNextPaging(FirstPagePagination(count().toInt())) {
            original.keys(it).also {
                it.results.forEach {
                    val values = get(it) ?: return@forEach
                    if (values == v) {
                        keys.add(it)
                    }
                }
            }
        }

        return keys.toList().paginate(pagination, reversed)
    }
}
