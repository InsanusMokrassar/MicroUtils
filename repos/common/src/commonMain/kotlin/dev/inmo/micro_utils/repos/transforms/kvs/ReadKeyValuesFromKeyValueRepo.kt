package dev.inmo.micro_utils.repos.transforms.kvs

import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.emptyPaginationResult
import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo

/**
 * Adapter that exposes a [ReadKeyValueRepo] storing iterables as a [ReadKeyValuesRepo].
 * Each key maps to a [ValuesIterable] in the underlying repo, which is exposed as a one-to-many relationship.
 *
 * @param Key The type of keys
 * @param Value The type of individual values within each iterable
 * @param ValuesIterable The iterable type storing multiple values per key
 * @param original The underlying [ReadKeyValueRepo] mapping keys to iterables of values
 */
open class ReadKeyValuesFromKeyValueRepo<Key, Value, ValuesIterable : Iterable<Value>>(
    private val original: ReadKeyValueRepo<Key, ValuesIterable>
) : ReadKeyValuesRepo<Key, Value> {
    /** Slice the stored iterable after choosing the traversal direction. */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> {
        val iterable = original.get(k = k) ?: return emptyPaginationResult(basePagination = pagination)
        return iterable.toList().paginate(
            with = pagination,
            reversed = reversed
        )
    }

    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = original.keys(pagination, reversed)

    /** Count every stored pair, including repeated values. Empty collections contribute zero. */
    override suspend fun count(): Long = original.getAll().values.sumOf {
        it.count().toLong()
    }

    override suspend fun count(k: Key): Long = original.get(k) ?.count() ?.toLong() ?: 0L

    override suspend fun contains(k: Key, v: Value): Boolean = original.get(k) ?.contains(v) == true

    override suspend fun contains(k: Key): Boolean = original.contains(k)

    /** Scan pages of keys independently of the number of key-value pairs. */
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

        return keys.toList().paginate(
            with = pagination,
            reversed = reversed
        )
    }
}
