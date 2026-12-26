package dev.inmo.micro_utils.repos.exposed

import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

/**
 * Reads an Exposed `Table` through JDBC transactions on [database]. Subclasses define the columns and
 * [ExposedCRUDRepo] mappings. Page queries use the order of [selectAll] without adding an `ORDER BY`.
 *
 * @param tableName SQL table name. An empty name lets Exposed derive it from the class.
 */
abstract class AbstractExposedReadCRUDRepo<ObjectType, IdType>(
    tableName: String
) :
    ReadCRUDRepo<ObjectType, IdType>,
    ExposedCRUDRepo<ObjectType, IdType>,
    Table(tableName)
{
    /** Decodes the requested slice with [asObject] and counts the full query in the same transaction. */
    override suspend fun getByPagination(pagination: Pagination): PaginationResult<ObjectType> {
        return transaction(db = database) {
            selectAll().paginate(pagination).map {
                it.asObject
            }.createPaginationResult(
                pagination,
                selectAll().count()
            )
        }
    }

    /** Maps the requested rows to IDs with [asId] and retains the full row count even for an empty page. */
    override suspend fun getIdsByPagination(pagination: Pagination): PaginationResult<IdType> {
        return transaction(db = database) {
            selectAll().paginate(pagination).map {
                it.asId
            }.createPaginationResult(
                pagination,
                selectAll().count()
            )
        }
    }
    /** Applies [selectById] with a one-row limit and decodes the first match, or returns `null` if absent. */
    override suspend fun getById(id: IdType): ObjectType? {
        return transaction(db = database) {
            selectAll().where {
                selectById(id)
            }.limit(1).firstOrNull() ?.asObject
        }
    }

    /** Checks for a row matching [selectById] without decoding its object. */
    override suspend fun contains(id: IdType): Boolean = transaction(db = database) {
        selectAll().where { selectById(id) }.limit(1).any()
    }

    /** Builds an ID-to-object map from one traversal of [selectAll]. */
    override suspend fun getAll(): Map<IdType, ObjectType> = transaction(database) {
        selectAll().associate { it.asId to it.asObject }
    }

    /** Counts the rows in [selectAll] inside a transaction on [database]. */
    override suspend fun count(): Long = transaction(db = database) { selectAll().count() }
}
