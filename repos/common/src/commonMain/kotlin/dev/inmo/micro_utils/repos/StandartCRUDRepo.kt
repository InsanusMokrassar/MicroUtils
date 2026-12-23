package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.changeResultsUnchecked
import dev.inmo.micro_utils.pagination.utils.getAllWithCurrentPaging
import dev.inmo.micro_utils.repos.pagination.maxPagePagination
import kotlinx.coroutines.flow.Flow

/**
 * Reads objects by their unique identifiers. For unchanged data, object and ID pages must
 * describe the same entries in the same order. The repository chooses that order.
 *
 * Every page must retain the requested page number and size and report the full [count] in
 * [PaginationResult.objectsNumber], even when the requested page is empty. Separate reads
 * can observe intervening writes.
 *
 * @param ObjectType Stored representation of an object, including any fields assigned on creation.
 * @param IdType Identifier of a single object.
 */
interface ReadCRUDRepo<ObjectType, IdType> : Repo {
    /** Returns the objects in [pagination] in repository order. A page beyond the last object is empty. */
    suspend fun getByPagination(pagination: Pagination): PaginationResult<ObjectType>

    /** Returns the IDs corresponding to the objects in [getByPagination] for the same [pagination]. */
    suspend fun getIdsByPagination(pagination: Pagination): PaginationResult<IdType>

    /** Returns the stored object identified by [id], or `null` when that ID is absent. */
    suspend fun getById(id: IdType): ObjectType?

    /** Returns whether [id] identifies a stored object. */
    suspend fun contains(id: IdType): Boolean

    /**
     * Returns all stored objects keyed by ID. The default requests IDs using [maxPagePagination]
     * and resolves them individually with [getById], skipping IDs that disappear during the scan.
     */
    suspend fun getAll(): Map<IdType, ObjectType> = getAllWithCurrentPaging(maxPagePagination()) {
        getIdsByPagination(it).let {
            it.changeResultsUnchecked(
                it.results.mapNotNull { it to (getById(it) ?: return@mapNotNull null) }
            )
        }
    }.toMap()

    /** Returns the number of stored objects across all pages. */
    suspend fun count(): Long
}
/** Alternative name for the read operations of [CRUDRepo]. */
typealias ReadStandardCRUDRepo<ObjectType, IdType> = ReadCRUDRepo<ObjectType, IdType>

/**
 * Type alias representing a pair of ID and updated value, used in batch update operations.
 *
 * @param IdType The type of the identifier
 * @param ValueType The type of the input value
 */
typealias UpdatedValuePair<IdType, ValueType> = Pair<IdType, ValueType>

/**
 * Returns the ID component of an [UpdatedValuePair].
 */
val <IdType> UpdatedValuePair<IdType, *>.id
    get() = first

/**
 * Returns the value component of an [UpdatedValuePair].
 */
val <ValueType> UpdatedValuePair<*, ValueType>.value
    get() = second

/**
 * Creates objects from inputs and addresses subsequent updates and deletions by ID.
 * Implementations must publish successful changes through the corresponding flows. Missing
 * IDs in update and delete requests produce no events. A batch alone gives no rollback
 * guarantee if an operation fails.
 *
 * @param ObjectType Stored objects returned to the caller and emitted to collectors.
 * @param IdType Identifier retained across updates.
 * @param InputValueType Data used to create an object or update an existing one.
 */
interface WriteCRUDRepo<ObjectType, IdType, InputValueType> : Repo {
    /** Emits each object returned by [create], including any fields assigned during creation. */
    val newObjectsFlow: Flow<ObjectType>

    /** Emits the final stored object once per ID updated by a call to [update]. */
    val updatedObjectsFlow: Flow<ObjectType>

    /** Emits each ID actually removed by [deleteById] once per deletion. */
    val deletedObjectsIdsFlow: Flow<IdType>

    /**
     * Creates objects from [values] and publishes each result through [newObjectsFlow].
     *
     * @return The successfully created objects in their stored form.
     */
    suspend fun create(values: List<InputValueType>): List<ObjectType>

    /**
     * Applies [value] to the existing object with [id] and publishes the result through [updatedObjectsFlow].
     *
     * @return The updated object, or `null` if [id] was absent. An update never creates a missing object.
     */
    suspend fun update(id: IdType, value: InputValueType): ObjectType?

    /**
     * Applies [values] in input order, skipping missing IDs. Each update of a repeated ID sees
     * the result of the preceding one. Publish only the final object for each updated ID through
     * [updatedObjectsFlow], even when the batch contains intermediate versions.
     *
     * @return One final object per successfully updated ID.
     */
    suspend fun update(values: List<UpdatedValuePair<IdType, InputValueType>>): List<ObjectType>

    /**
     * Deletes the existing objects identified by [ids]. Ignore absent and repeated IDs and
     * publish each actual deletion once through [deletedObjectsIdsFlow].
     */
    suspend fun deleteById(ids: List<IdType>)
}
/** Alternative name for the write operations of [CRUDRepo]. */
typealias WriteStandardCRUDRepo<ObjectType, IdType, InputValueType> = WriteCRUDRepo<ObjectType, IdType, InputValueType>

/**
 * Mirrors [WriteCRUDRepo.newObjectsFlow] under the name [onNewObjects] for consistency with KV repos naming.
 */
val <ObjectType> WriteCRUDRepo<ObjectType, *, *>.onNewObjects: Flow<ObjectType>
    get() = newObjectsFlow

/**
 * Mirrors [WriteCRUDRepo.updatedObjectsFlow] under the name [onUpdatedObjects] for consistency with KV repos naming.
 */
val <ObjectType> WriteCRUDRepo<ObjectType, *, *>.onUpdatedObjects: Flow<ObjectType>
    get() = updatedObjectsFlow

/**
 * Mirrors [WriteCRUDRepo.deletedObjectsIdsFlow] under the name [onDeletedObjectsIds] for consistency with KV repos naming.
 */
val <IdType> WriteCRUDRepo<*, IdType, *>.onDeletedObjectsIds: Flow<IdType>
    get() = deletedObjectsIdsFlow

/**
 * Vararg overload of [WriteCRUDRepo.create] for convenience.
 *
 * @param values Input values to create objects from
 * @return List of created [ObjectType] instances
 */
suspend fun <ObjectType, IdType, InputValueType> WriteCRUDRepo<ObjectType, IdType, InputValueType>.create(
    vararg values: InputValueType
): List<ObjectType> = create(values.toList())

/**
 * Submits [values] as one ordered batch. Repeated IDs produce one final result and event each.
 *
 * @return The final object for each updated ID.
 */
suspend fun <ObjectType, IdType, InputValueType> WriteCRUDRepo<ObjectType, IdType, InputValueType>.update(
    vararg values: UpdatedValuePair<IdType, InputValueType>
): List<ObjectType> = update(values.toList())

/**
 * Vararg overload of [WriteCRUDRepo.deleteById] for convenience.
 *
 * @param ids Identifiers of objects to delete
 */
suspend fun <ObjectType, IdType, InputValueType> WriteCRUDRepo<ObjectType, IdType, InputValueType>.deleteById(
    vararg ids: IdType
) = deleteById(ids.toList())

/**
 * Reads and writes the same collection of objects. A successful creation or update must be
 * visible under the object's ID, and a deleted ID must disappear from lookups, pages and counts.
 *
 * @param ObjectType Stored representation returned by both reads and writes.
 * @param IdType Identifier shared by lookups, updates and deletions.
 * @param InputValueType Input used for creation and updates.
 */
interface CRUDRepo<ObjectType, IdType, InputValueType> : ReadCRUDRepo<ObjectType, IdType>,
    WriteCRUDRepo<ObjectType, IdType, InputValueType>
/** Alternative name for [CRUDRepo]. */
typealias StandardCRUDRepo<ObjectType, IdType, InputValueType> = CRUDRepo<ObjectType, IdType, InputValueType>

/**
 * Forwards queries to [readDelegate] and mutations and change flows to [writeDelegate].
 * The delegates must refer to the same data and agree on object IDs. This wrapper performs
 * no copying or synchronization between them.
 *
 * @param readDelegate Supplies objects, IDs, pages and counts.
 * @param writeDelegate Performs writes and supplies the corresponding notifications.
 */
class DelegateBasedCRUDRepo<ObjectType, IdType, InputValueType>(
    readDelegate: ReadCRUDRepo<ObjectType, IdType>,
    writeDelegate: WriteCRUDRepo<ObjectType, IdType, InputValueType>
) : CRUDRepo<ObjectType, IdType, InputValueType>,
    ReadCRUDRepo<ObjectType, IdType> by readDelegate,
    WriteCRUDRepo<ObjectType, IdType, InputValueType> by writeDelegate
