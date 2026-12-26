package dev.inmo.micro_utils.repos.transforms.crud

import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import dev.inmo.micro_utils.repos.ReadKeyValueRepo

/**
 * Treats each key of [original] as the ID of its stored object. Pages of IDs and objects
 * come from the delegate's key and value pages in their default order. No objects are copied.
 *
 * @param original Key-value store that supplies every read.
 */
open class ReadCRUDFromKeyValueRepo<RegisteredType, IdType>(
    /** All queries read through this property, including the two corresponding page queries. */
    protected open val original: ReadKeyValueRepo<IdType, RegisteredType>
) : ReadCRUDRepo<RegisteredType, IdType> {
    /** Tests whether the delegate contains [id] as a key. */
    override suspend fun contains(id: IdType): Boolean = original.contains(id)

    /** Uses the number of keys as the number of objects. */
    override suspend fun count(): Long = original.count()

    /** Returns the delegate's key-to-object map without rebuilding it from pages. */
    override suspend fun getAll(): Map<IdType, RegisteredType> = original.getAll()

    /** Uses the delegate's value page in its normal key order. */
    override suspend fun getByPagination(pagination: Pagination): PaginationResult<RegisteredType> = original.values(pagination)

    /** Uses the corresponding page of keys as the page of IDs. */
    override suspend fun getIdsByPagination(pagination: Pagination): PaginationResult<IdType> = original.keys(pagination)

    /** Looks up [id] as a key, preserving a missing result as `null`. */
    override suspend fun getById(id: IdType): RegisteredType? = original.get(id)
}
