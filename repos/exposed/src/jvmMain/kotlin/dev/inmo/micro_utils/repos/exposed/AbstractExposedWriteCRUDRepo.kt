package dev.inmo.micro_utils.repos.exposed

import dev.inmo.micro_utils.repos.UpdatedValuePair
import dev.inmo.micro_utils.repos.WriteCRUDRepo
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import org.jetbrains.exposed.v1.core.statements.InsertStatement
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.util.Objects

/**
 * Writes CRUD objects through Exposed statements. Subclasses map input fields to the statement builder
 * and convert completed inserts to objects. Updates read the stored row back using [selectById].
 * Change events are emitted after the database work and any result transformation hooks.
 *
 * @param flowsChannelsSize Extra buffer capacity for each change flow, in addition to replay.
 * @param tableName SQL table name. An empty name lets Exposed derive it from the class.
 * @param replyCacheInFlows Number of recent events each flow replays to new collectors.
 * @param onBufferOverflowBehaviour Policy for a full flow buffer when collectors fall behind.
 */
abstract class AbstractExposedWriteCRUDRepo<ObjectType, IdType, InputValueType>(
    flowsChannelsSize: Int = 0,
    tableName: String = "",
    replyCacheInFlows: Int = 0,
    onBufferOverflowBehaviour: BufferOverflow = BufferOverflow.SUSPEND
) :
    AbstractExposedReadCRUDRepo<ObjectType, IdType>(tableName),
    ExposedCRUDRepo<ObjectType, IdType>,
    WriteCRUDRepo<ObjectType, IdType, InputValueType>
{
    /** Accepts the objects returned by [onAfterCreate] in result order. */
    protected open val _newObjectsFlow = MutableSharedFlow<ObjectType>(replyCacheInFlows, flowsChannelsSize, onBufferOverflowBehaviour)
    /** Receives the final results of single and batch updates. */
    protected open val _updatedObjectsFlow = MutableSharedFlow<ObjectType>(replyCacheInFlows, flowsChannelsSize, onBufferOverflowBehaviour)
    /** Receives requested IDs that disappeared during the delete transaction. */
    protected open val _deletedObjectsIdsFlow = MutableSharedFlow<IdType>(replyCacheInFlows, flowsChannelsSize, onBufferOverflowBehaviour)

    /** Shares the objects returned by [create] with the configured replay and buffering. */
    override val newObjectsFlow: Flow<ObjectType> by lazy {
        _newObjectsFlow.asSharedFlow()
    }
    /** Shares update results. A batch reports the final object for each successfully updated ID. */
    override val updatedObjectsFlow: Flow<ObjectType> by lazy {
        _updatedObjectsFlow.asSharedFlow()
    }
    /** Reports each deleted ID once per call in order of first appearance. */
    override val deletedObjectsIdsFlow: Flow<IdType> by lazy {
        _deletedObjectsIdsFlow.asSharedFlow()
    }

    /** Builds the stored object from [value] and the completed insert, including any generated ID. */
    protected abstract fun InsertStatement<Number>.asObject(value: InputValueType): ObjectType

    /**
     * Assigns the columns for [value] on the supplied statement [it]. Both inserts and updates use this hook.
     *
     * @param id Existing ID for an update, or the result of [createAndInsertId] for an insert. A `null` ID
     * allows the database or the subclass to generate it during insertion.
     */
    protected abstract fun update(id: IdType?, value: InputValueType, it: UpdateBuilder<Int>)

    /**
     * May allocate an ID and write it to [it] before the other columns are assigned.
     *
     * @return The allocated ID passed to [update], or `null` by default for database-generated IDs.
     */
    protected open fun createAndInsertId(value: InputValueType, it: UpdateBuilder<Int>): IdType? = null

    /** Calls [createAndInsertId] first, then fills the remaining insert fields through [update]. */
    protected open fun insert(value: InputValueType, it: UpdateBuilder<Int>) {
        val id = createAndInsertId(value, it)
        update(id, value, it as UpdateBuilder<Int>)
    }

    /** Runs once before the insert transaction. Throwing here prevents the batch from starting. */
    protected open suspend fun onBeforeCreate(value: List<InputValueType>) {}

    /**
     * Runs after the insert transaction with each input paired with its decoded object.
     *
     * @return Objects to return and emit, in input order by default.
     */
    protected open suspend fun onAfterCreate(
        values: List<Pair<InputValueType, ObjectType>>
    ): List<ObjectType> = values.map { it.second }
    /** Inserts one input and decodes the statement result, leaving publication to [create]. */
    private fun createWithoutNotification(value: InputValueType): ObjectType {
        return transaction(database) {
            insert { insert(value, it) }.asObject(value)
        }
    }

    /**
     * Runs [onBeforeCreate], inserts the batch in input order in one transaction and passes the results to
     * [onAfterCreate]. Each object in the returned list is emitted through [newObjectsFlow].
     */
    override suspend fun create(values: List<InputValueType>): List<ObjectType> {
        onBeforeCreate(values)
        return transaction(db = database) {
            values.map { value -> value to createWithoutNotification(value) }
        }.let {
            onAfterCreate(it)
        }.onEach {
            _newObjectsFlow.emit(it)
        }
    }

    /** Receives all requested changes, including repeated IDs, before the first update statement. */
    protected open suspend fun onBeforeUpdate(value: List<UpdatedValuePair<IdType, InputValueType>>) {}
    /**
     * Receives the last successful input and stored object for each updated ID.
     * A single update with no matching object skips this hook.
     *
     * @return Objects to publish and return. The single-ID overload uses only the first result.
     */
    protected open suspend fun onAfterUpdate(
        value: List<UpdatedValuePair<InputValueType, ObjectType>>
    ): List<ObjectType> = value.map { it.second }
    /**
     * Updates the matching row and queries it again if the update affected any rows.
     *
     * @return The reloaded object or `null` if the update affected no rows or the row is no longer present.
     */
    private fun updateWithoutNotification(id: IdType, value: InputValueType): ObjectType? {
        return transaction(db = database) {
            update(
                {
                    selectById( id)
                }
            ) {
                update(id, value, it as UpdateBuilder<Int>)
            }
        }.let {
            if (it > 0) {
                transaction(db = database) {
                    selectAll().where {
                        selectById(id)
                    }.limit(1).firstOrNull() ?.asObject
                }
            } else {
                null
            }
        }
    }

    /**
     * Applies [value] to [id] and reloads the row in a second transaction if the update affected a row.
     *
     * @return The first result from [onAfterUpdate], also emitted through [updatedObjectsFlow], or
     * `null` if no row was reloaded or the hook returned an empty list.
     */
    override suspend fun update(id: IdType, value: InputValueType): ObjectType? {
        onBeforeUpdate(listOf(id to value))
        return updateWithoutNotification(id, value).let {
            onAfterUpdate(listOf(value to (it ?: return@let emptyList())))
        }.firstOrNull().also {
            if (it != null) {
                _updatedObjectsFlow.emit(it)
            }
        }
    }
    /**
     * Applies [values] in order within one transaction, skipping missing rows. Repeated IDs retain their
     * first successful position and last successful result.
     *
     * @return The list from [onAfterUpdate]. Each object in the list is emitted through [updatedObjectsFlow].
     */
    override suspend fun update(values: List<UpdatedValuePair<IdType, InputValueType>>): List<ObjectType> {
        onBeforeUpdate(values)
        return (
            transaction(db = database) {
                val updated = mutableMapOf<IdType, Pair<InputValueType, ObjectType>>()
                values.forEach { (id, value) ->
                    val result = updateWithoutNotification(id, value) ?: return@forEach
                    updated[id] = value to result
                }
                updated.values.toList()
            }
        ).let {
            onAfterUpdate(it)
        }.onEach {
            _updatedObjectsFlow.emit(it)
        }
    }
    /** Receives the original ID list before existence checks and deletion, including duplicates. */
    protected open suspend fun onBeforeDelete(ids: List<IdType>) {}
    /**
     * Checks membership before and after the batch delete in one transaction. Reports each ID that
     * disappeared once in request order, skipping missing rows and rows preserved by triggers.
     */
    override suspend fun deleteById(ids: List<IdType>) {
        onBeforeDelete(ids = ids)
        if (ids.isEmpty()) return

        val requested = ids.distinct()
        transaction(db = database) {
            val existing = selectAll().where {
                selectByIds(requested)
            }.mapTo(destination = mutableSetOf()) {
                it.asId
            }
            if (existing.isEmpty()) return@transaction emptyList()

            val matched = selectByIds(existing.toList())
            deleteWhere {
                matched
            }
            selectAll().where(predicate = matched).forEach {
                existing.remove(element = it.asId)
            }
            requested.filter {
                it in existing
            }
        }.forEach {
            _deletedObjectsIdsFlow.emit(value = it)
        }
    }
}
