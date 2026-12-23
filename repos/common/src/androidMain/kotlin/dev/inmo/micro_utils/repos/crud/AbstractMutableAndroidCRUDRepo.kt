package dev.inmo.micro_utils.repos.crud

import android.content.ContentValues
import dev.inmo.micro_utils.common.mapNotNullA
import dev.inmo.micro_utils.repos.*
import kotlinx.coroutines.flow.*

/**
 * Maps inputs to [ContentValues] and writes them to the SQLite table used by [AbstractAndroidCRUDRepo].
 * Creation reloads rows by the internal `_id` column, which must correspond to SQLite's returned row ID.
 * Updates and deletions use [idColumnName]. Writes and subsequent reads use separate transaction calls.
 *
 * @param helper Opens the database and runs the repository's transactions.
 * @param replyInFlows Number of recent events replayed to new collectors of each change flow.
 * @param extraBufferCapacityInFlows Additional events each flow can buffer for slow collectors.
 */
abstract class AbstractMutableAndroidCRUDRepo<ObjectType, IdType, InputValueType>(
    helper: StandardSQLHelper,
    replyInFlows: Int = 0,
    extraBufferCapacityInFlows: Int = 64
) : WriteCRUDRepo<ObjectType, IdType, InputValueType>,
    AbstractAndroidCRUDRepo<ObjectType, IdType>(helper),
    CRUDRepo<ObjectType, IdType, InputValueType> {
    /** Receives objects reloaded using the row IDs returned by SQLite inserts. */
    protected val newObjectsChannel = MutableSharedFlow<ObjectType>(replyInFlows, extraBufferCapacityInFlows)
    /** Receives objects read back by public ID after updates. */
    protected val updateObjectsChannel = MutableSharedFlow<ObjectType>(replyInFlows, extraBufferCapacityInFlows)
    /** Receives IDs whose delete statements affected at least one row. */
    protected val deleteObjectsIdsChannel = MutableSharedFlow<IdType>(replyInFlows, extraBufferCapacityInFlows)
    /** Publishes the objects returned by [create] in input order. */
    override val newObjectsFlow: Flow<ObjectType> = newObjectsChannel.asSharedFlow()
    /** Publishes reloaded objects, with at most one result per ID in a batch. */
    override val updatedObjectsFlow: Flow<ObjectType> = updateObjectsChannel.asSharedFlow()
    /** Reports the IDs actually removed by [deleteById]. */
    override val deletedObjectsIdsFlow: Flow<IdType> = deleteObjectsIdsChannel.asSharedFlow()

    /**
     * Builds the column assignments for an insert when [id] is `null` or for an update of the supplied ID.
     * Batch updates pass the result directly to SQLite, so each batch entry must assign at least one column.
     */
    protected abstract suspend fun InputValueType.asContentValues(id: IdType? = null): ContentValues

    /**
     * Converts all inputs, performs the inserts in one blocking transaction, then looks up the returned row IDs
     * in a read transaction. Insert return codes are used directly for lookup.
     *
     * @return The objects found by the lookups, also emitted through [newObjectsFlow].
     */
    override suspend fun create(values: List<InputValueType>): List<ObjectType> {
        val valuesContentValues = values.map { it.asContentValues() }
        val indexes = helper.blockingWritableTransaction {
            valuesContentValues.map {
                insert(tableName, null, it)
            }
        }
        return helper.readableTransaction {
            indexes.mapNotNullA { i ->
                select(
                    tableName,
                    selection = "$internalId=?",
                    selectionArgs = arrayOf(i.toString())
                ).use { c ->
                    if (c.moveToFirst()) {
                        c.toObject()
                    } else {
                        null
                    }
                }
            }
        }.also {
            it.forEach {
                newObjectsChannel.emit(it)
            }
        }
    }

    /** Deletes each requested ID in one blocking transaction and emits only IDs whose deletion affected rows. */
    override suspend fun deleteById(ids: List<IdType>) {
        val deleted = mutableListOf<IdType>()
        helper.blockingWritableTransaction {
            for (id in ids) {
                delete(tableName, "$idColumnName=?", arrayOf(id.asId)).also {
                    if (it > 0) {
                        deleted.add(id)
                    }
                }
            }
        }
        for (deletedItem in deleted) {
            deleteObjectsIdsChannel.emit(deletedItem)
        }
    }

    /**
     * Updates [id] in a blocking transaction when the mapped columns are nonempty, then calls [getById]
     * even if no SQL update ran.
     *
     * @return The reloaded object, also emitted through [updatedObjectsFlow], or `null` if the ID is absent.
     */
    override suspend fun update(id: IdType, value: InputValueType): ObjectType? {
        val asContentValues = value.asContentValues(id)
        if (asContentValues.keySet().isNotEmpty()) {
            helper.blockingWritableTransaction {
                update(
                    tableName,
                    asContentValues,
                    "$idColumnName=?",
                    arrayOf(id.asId)
                )
            }
        }
        return getById(id) ?.also {
            updateObjectsChannel.emit(it)
        }
    }

    /**
     * Applies all changes in order within a single transaction. Afterward reads, emits and returns the
     * final object for each distinct ID still present, in order of first appearance.
     */
    override suspend fun update(values: List<UpdatedValuePair<IdType, InputValueType>>): List<ObjectType> {
        val contentValues = values.map { (id, value) -> id to value.asContentValues(id) }
        helper.writableTransaction {
            contentValues.forEach { (id, contentValues) ->
                update(
                    tableName,
                    contentValues,
                    "$idColumnName=?",
                    arrayOf(id.asId)
                )
            }
        }
        return values.distinctBy {
            it.first
        }.mapNotNullA {
            getById(it.first)
        }.also {
            it.forEach {
                updateObjectsChannel.emit(it)
            }
        }
    }

    /** Opens an unbounded cursor in a blocking read transaction and returns its row count. */
    override suspend fun count(): Long = helper.blockingReadableTransaction { select(tableName).use { it.count.toLong() } }
}
