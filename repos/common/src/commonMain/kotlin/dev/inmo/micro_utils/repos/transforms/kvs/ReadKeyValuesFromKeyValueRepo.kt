package dev.inmo.micro_utils.repos.transforms.kvs

import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.emptyPaginationResult
import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo

/**
 * Uses the first occurrence of each value in [original]. Iteration order defines the
 * list order, so reading the same entry repeatedly requires a reusable iterable. The
 * underlying store determines which keys exist, including any stored empty collections.
 *
 * @param original Key-value store of iterable values.
 */
open class ReadKeyValuesFromKeyValueRepo<Key, Value, ValuesIterable : Iterable<Value>>(
    private val original: ReadKeyValueRepo<Key, ValuesIterable>
) : ReadKeyValuesRepo<Key, Value> {
    /**
     * Deduplicates the iterable at [k] before applying [reversed] and [pagination].
     * A missing key produces an empty page with the requested number and size.
     */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> {
        val iterable = original.get(k) ?: return emptyPaginationResult(pagination)
        return iterable.distinct().paginate(
            with = pagination,
            reversed = reversed
        )
    }

    /** Forwards unfiltered key pages, including their distinct-key totals, to the caller. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = original.keys(pagination, reversed)

    /** Sums the number of distinct values under each key. */
    override suspend fun count(): Long = original.getAll().values.sumOf {
        it.toSet().size.toLong()
    }

    /** Counts distinct elements in the stored iterable, returning zero for an absent key. */
    override suspend fun count(k: Key): Long = original.get(k = k)?.toSet()?.size?.toLong() ?: 0L

    /** Tests membership of [v] in the stored iterable, returning `false` when [k] is absent. */
    override suspend fun contains(k: Key, v: Value): Boolean = original.get(k) ?.contains(v) == true

    /** Checks key presence directly, without iterating the stored values. */
    override suspend fun contains(k: Key): Boolean = original.contains(k)

    /**
     * Scans the backing key pages and checks the iterable at each key for [v]. Collects
     * matching keys once each in encounter order before applying reversal and pagination.
     */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> {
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

        return keys.toList().paginate(pagination, reversed)
    }
}
