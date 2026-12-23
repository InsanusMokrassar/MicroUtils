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
 * Uses CRUD IDs as keys and the registered objects as values. Forward pages follow
 * the delegate's order. Reverse pages use the object count to locate the corresponding
 * forward page and may also read its predecessor when the last page is short.
 * The count and page reads are separate, so concurrent writes can shift boundaries.
 *
 * @param original CRUD repository whose ID and object pages describe the same entries.
 */
@JvmInline
value class ReadKeyValueFromCRUDRepo<Key, Value>(
    private val original: ReadCRUDRepo<Value, Key>
) : ReadKeyValueRepo<Key, Value> {
    /** Looks up [k] as a CRUD ID and passes through `null` for an unknown ID. */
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

    /** Loads the matching object page and reconstructs the requested reverse slice if needed. */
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

    /** Uses the same page calculation as [values] on the delegate's ID pages. */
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

    /** Returns the delegate's map of IDs to registered objects directly. */
    override suspend fun getAll(): Map<Key, Value> = original.getAll()

    /** Counts registered objects, one per ID. */
    override suspend fun count(): Long = original.count()

    /** Checks ID membership through the CRUD repository. */
    override suspend fun contains(key: Key): Boolean = original.contains(key)
}
