package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.*
import kotlinx.coroutines.flow.*

/**
 * Reads objects in the iteration order of the backing map's keys. Each page and its total are
 * computed under a single read permit.
 *
 * @param map Live mapping from IDs to stored objects.
 * @param locker Lock to share with any writer that mutates [map].
 */
class ReadMapCRUDRepo<ObjectType, IdType>(
    private val map: Map<IdType, ObjectType> = emptyMap(),
    private val locker: SmartRWLocker = SmartRWLocker()
) : ReadCRUDRepo<ObjectType, IdType> {
    /** Selects a page of IDs, then resolves their non-null objects while retaining the full map size as the total. */
    override suspend fun getByPagination(pagination: Pagination): PaginationResult<ObjectType> {
        return locker.withReadAcquire {
            map.keys.drop(pagination.firstIndex).take(pagination.size).mapNotNull {
                map[it]
            }.createPaginationResult(
                pagination,
                map.size.toLong()
            )
        }
    }

    /** Slices the same key sequence as [getByPagination] without looking up the objects. */
    override suspend fun getIdsByPagination(pagination: Pagination): PaginationResult<IdType> {
        return locker.withReadAcquire {
            map.keys.drop(pagination.firstIndex).take(pagination.size).createPaginationResult(
                pagination,
                map.size.toLong()
            )
        }
    }

    /** Returns the stored object reference or `null` if [id] is absent. */
    override suspend fun getById(id: IdType): ObjectType? = locker.withReadAcquire {
        map[id]
    }

    /** Checks key membership even if [id] maps to a null object. */
    override suspend fun contains(id: IdType): Boolean = locker.withReadAcquire {
        map.containsKey(id)
    }

    /** Copies the ID mapping under a read permit, sharing the stored objects with the original map. */
    override suspend fun getAll(): Map<IdType, ObjectType> = locker.withReadAcquire {
        map.toMap()
    }

    /** Reads the number of distinct IDs directly from the map size. */
    override suspend fun count(): Long = locker.withReadAcquire {
        map.size.toLong()
    }
}

/**
 * Applies each batch under a write lock and publishes its results after releasing the lock.
 * [createObject] and [updateObject] run inside the lock and must avoid reacquiring it.
 * If a callback throws, earlier changes remain in the map. A failed update still reports
 * those changes, while a failed creation emits no events.
 *
 * @param map Storage updated in place by the repository.
 * @param locker Lock to share with other readers and writers of [map].
 */
abstract class WriteMapCRUDRepo<ObjectType, IdType, InputValueType>(
    /** Live storage available to [createObject] and [updateObject] while the writer holds [locker]. */
    protected val map: MutableMap<IdType, ObjectType> = mutableMapOf(),
    /** Guards each complete batch, including its callbacks. */
    protected val locker: SmartRWLocker = SmartRWLocker()
) : WriteCRUDRepo<ObjectType, IdType, InputValueType> {
    /** Receives the objects returned by [create] in input order. */
    protected open val _newObjectsFlow: MutableSharedFlow<ObjectType> = MapsReposDefaultMutableSharedFlow()
    /** Publishes each creation, including objects assigned an ID already in use. */
    override val newObjectsFlow: Flow<ObjectType> by lazy { _newObjectsFlow.asSharedFlow() }
    /** Receives the final object for each ID updated by a call. */
    protected open val _updatedObjectsFlow: MutableSharedFlow<ObjectType> = MapsReposDefaultMutableSharedFlow()
    /** Publishes the stored replacements after [update] releases the write lock. */
    override val updatedObjectsFlow: Flow<ObjectType> by lazy { _updatedObjectsFlow.asSharedFlow() }
    /** Receives IDs whose removal returned a non-null object. */
    protected open val _deletedObjectsIdsFlow: MutableSharedFlow<IdType> = MapsReposDefaultMutableSharedFlow()
    /** Publishes successful deletions in request order. */
    override val deletedObjectsIdsFlow: Flow<IdType> by lazy { _deletedObjectsIdsFlow.asSharedFlow() }

    /**
     * Validates [newValue] and builds a replacement for the latest [old] object at [id].
     * Both update overloads call this hook under the write lock for each non-null lookup.
     * Subclasses migrating from an override of `update(id, value)` should move shared checks
     * here. Batch updates do not call the public single-object overload.
     */
    protected abstract suspend fun updateObject(
        newValue: InputValueType,
        id: IdType,
        old: ObjectType
    ): ObjectType

    /** Chooses the ID and object to store for [newValue]. Reusing an ID overwrites its current object. */
    protected abstract suspend fun createObject(newValue: InputValueType): Pair<IdType, ObjectType>

    /** Stores each [createObject] result in sequence, then emits and returns all created objects in input order. */
    override suspend fun create(values: List<InputValueType>): List<ObjectType> {
        return locker.withWriteLock {
            values.map {
                val (id, newObject) = createObject(it)
                map[id] = newObject
                newObject
            }
        }.onEach {
            _newObjectsFlow.emit(it)
        }
    }

    /**
     * Replaces an existing object under the caller's write lock. Records even a null
     * replacement in [updated] so a batch can distinguish it from a skipped lookup.
     */
    private suspend fun updateLocked(
        id: IdType,
        value: InputValueType,
        updated: MutableMap<IdType, ObjectType>? = null
    ): ObjectType? {
        val result = updateObject(
            newValue = value,
            id = id,
            old = map[id] ?: return null
        )
        map[id] = result
        updated?.put(
            key = id,
            value = result
        )
        return result
    }

    /**
     * Applies [updateObject] only when [id] has a non-null object and publishes a non-null
     * replacement after releasing the lock. Put validation shared with batches in [updateObject].
     *
     * @return The stored replacement, or `null` if the lookup failed or the callback returned `null`.
     */
    override suspend fun update(
        id: IdType,
        value: InputValueType
    ): ObjectType? {
        return locker.withWriteLock {
            updateLocked(
                id = id,
                value = value
            )
        }?.also {
            _updatedObjectsFlow.emit(value = it)
        }
    }

    /**
     * Applies updates in input order, skipping missing IDs and null objects. Each repeated ID sees
     * the previous replacement from the same batch. If a step fails, releases the lock,
     * publishes the final replacements already stored and rethrows the original failure.
     * Waiting for space in a custom event buffer remains cancellable.
     *
     * @return The final object for each updated ID in order of first update, also emitted to [updatedObjectsFlow].
     */
    override suspend fun update(values: List<UpdatedValuePair<IdType, InputValueType>>): List<ObjectType> {
        val updated = linkedMapOf<IdType, ObjectType>()
        val writeResult = runCatching {
            locker.withWriteLock {
                values.forEach { (id, input) ->
                    updateLocked(
                        id = id,
                        value = input,
                        updated = updated
                    )
                }
            }
        }

        for (result in updated.values) {
            try {
                val updates = _updatedObjectsFlow
                if (!updates.tryEmit(value = result)) {
                    updates.emit(value = result)
                }
            } catch (failure: Throwable) {
                val writeFailure = writeResult.exceptionOrNull() ?: throw failure
                writeFailure.addSuppressed(exception = failure)
            }
        }

        writeResult.getOrThrow()
        return updated.values.toList()
    }

    /** Removes [ids] in sequence and emits each non-null ID whose removal returned a non-null object. */
    override suspend fun deleteById(ids: List<IdType>) {
        locker.withWriteLock {
            ids.mapNotNull {
                it.takeIf { map.remove(it) != null }
            }
        }.onEach { _deletedObjectsIdsFlow.emit(it) }
    }

}

/**
 * Combines [ReadMapCRUDRepo] with the creation and update hooks of [WriteMapCRUDRepo].
 *
 * @param map Storage shared by the reader and writer. Its key iteration order determines page order.
 * @param locker Coordinates reads with mutations and the hooks that build objects.
 */
abstract class MapCRUDRepo<ObjectType, IdType, InputValueType>(
    map: MutableMap<IdType, ObjectType>,
    locker: SmartRWLocker = SmartRWLocker()
) : CRUDRepo<ObjectType, IdType, InputValueType>,
    ReadCRUDRepo<ObjectType, IdType> by ReadMapCRUDRepo(map, locker),
    WriteMapCRUDRepo<ObjectType, IdType, InputValueType>(map, locker)

/**
 * Creates a CRUD view of [map]. Both callbacks receive the live map under the write lock and
 * can inspect the effects of earlier inputs in the batch.
 *
 * @param updateCallback Builds the replacement from the input, ID and current object.
 * @param locker Lock to use for any concurrent access to [map].
 * @param createCallback Returns the ID and object to store for each input.
 */
fun <ObjectType, IdType, InputValueType> MapCRUDRepo(
    map: MutableMap<IdType, ObjectType>,
    updateCallback: suspend MutableMap<IdType, ObjectType>.(newValue: InputValueType, id: IdType, old: ObjectType) -> ObjectType,
    locker: SmartRWLocker = SmartRWLocker(),
    createCallback: suspend MutableMap<IdType, ObjectType>.(newValue: InputValueType) -> Pair<IdType, ObjectType>
) = object : MapCRUDRepo<ObjectType, IdType, InputValueType>(map, locker) {
    /** Runs the supplied update callback against the map before replacing [old]. */
    override suspend fun updateObject(
        newValue: InputValueType,
        id: IdType,
        old: ObjectType
    ): ObjectType = map.updateCallback(newValue, id, old)

    /** Lets the creation callback inspect existing IDs before the repository inserts its result. */
    override suspend fun createObject(newValue: InputValueType): Pair<IdType, ObjectType> = map.createCallback(newValue)
}

/**
 * Starts with an empty insertion-ordered map. [createCallback] assigns IDs and [updateCallback]
 * computes replacements for existing objects, both under the write lock of [locker].
 */
fun <ObjectType, IdType, InputValueType> MapCRUDRepo(
    updateCallback: suspend MutableMap<IdType, ObjectType>.(newValue: InputValueType, id: IdType, old: ObjectType) -> ObjectType,
    locker: SmartRWLocker = SmartRWLocker(),
    createCallback: suspend MutableMap<IdType, ObjectType>.(newValue: InputValueType) -> Pair<IdType, ObjectType>
) = MapCRUDRepo(mutableMapOf(), updateCallback, locker, createCallback)

/**
 * Exposes this map directly as a [MapCRUDRepo]. Both callbacks run on this map under [locker].
 * Direct changes to the map bypass repository notifications.
 */
fun <ObjectType, IdType, InputValueType> MutableMap<IdType, ObjectType>.asCrudRepo(
    updateCallback: suspend MutableMap<IdType, ObjectType>.(newValue: InputValueType, id: IdType, old: ObjectType) -> ObjectType,
    locker: SmartRWLocker = SmartRWLocker(),
    createCallback: suspend MutableMap<IdType, ObjectType>.(newValue: InputValueType) -> Pair<IdType, ObjectType>
) = MapCRUDRepo(this, updateCallback, locker, createCallback)
