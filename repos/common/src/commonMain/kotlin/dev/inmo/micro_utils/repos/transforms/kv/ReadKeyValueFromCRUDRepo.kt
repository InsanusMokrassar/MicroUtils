package dev.inmo.micro_utils.repos.transforms.kv

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.changeResults
import dev.inmo.micro_utils.pagination.createPaginationResult
import dev.inmo.micro_utils.pagination.emptyPaginationResult
import dev.inmo.micro_utils.pagination.previousPage
import dev.inmo.micro_utils.pagination.utils.doForAllWithNextPaging
import dev.inmo.micro_utils.pagination.utils.optionallyReverse
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import dev.inmo.micro_utils.repos.pagination.getAll
import dev.inmo.micro_utils.repos.transforms.kvs.ReadKeyValuesFromKeyValueRepo
import kotlin.jvm.JvmInline

/**
 * Inline value class adapter that exposes a [ReadCRUDRepo] as a [ReadKeyValueRepo].
 * Maps key-value read operations to the underlying CRUD repository operations,
 * treating CRUD IDs as keys and CRUD objects as values.
 *
 * @param Key The type of keys (maps to [ReadCRUDRepo] ID type)
 * @param Value The type of values (maps to [ReadCRUDRepo] object type)
 * @param original The underlying [ReadCRUDRepo] to delegate operations to
 */
@JvmInline
value class ReadKeyValueFromCRUDRepo<Key, Value>(
    private val original: ReadCRUDRepo<Value, Key>
) : ReadKeyValueRepo<Key, Value> {
    override suspend fun get(k: Key): Value? = original.getById(k)

    /** A short last page shifts every reverse boundary. Join at most two adjacent forward pages. */
    private suspend fun <T> PaginationResult<T>.reverseSlice(
        requested: Pagination,
        load: suspend (Pagination) -> PaginationResult<T>
    ): PaginationResult<T> {
        if (size == 0 || results.isEmpty()) {
            return emptyPaginationResult(
                basePagination = requested,
                objectsNumber = objectsNumber
            )
        }
        val remainder = (objectsNumber % size).toInt()
        val slice = when {
            remainder == 0 -> results
            page == 0 -> results.take(n = remainder)
            else -> load(previousPage()).results.takeLast(n = size - remainder) + results.take(n = remainder)
        }

        return slice.reversed().createPaginationResult(
            pagination = requested,
            commonObjectsNumber = objectsNumber
        )
    }

    override suspend fun values(pagination: Pagination, reversed: Boolean): PaginationResult<Value> = original.getByPagination(
        pagination.optionallyReverse(count(), reversed)
    ).let {
        if (reversed) {
            it.reverseSlice(
                requested = pagination,
                load = original::getByPagination
            )
        } else {
            it
        }
    }

    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<Key> = original.getIdsByPagination(
        pagination.optionallyReverse(count(), reversed)
    ).let {
        if (reversed) {
            it.reverseSlice(
                requested = pagination,
                load = original::getIdsByPagination
            )
        } else {
            it
        }
    }

    override suspend fun getAll(): Map<Key, Value> = original.getAll()

    override suspend fun count(): Long = original.count()

    override suspend fun contains(key: Key): Boolean = original.contains(key)
}
