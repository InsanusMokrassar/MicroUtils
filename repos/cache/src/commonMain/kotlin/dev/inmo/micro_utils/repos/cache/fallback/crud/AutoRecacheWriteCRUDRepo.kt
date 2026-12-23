package dev.inmo.micro_utils.repos.cache.fallback.crud

import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.FallbackCacheRepo
import dev.inmo.micro_utils.repos.cache.fallback.FallbackStorage
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Writes to the source first and updates the fallback map with the returned records or removed
 * IDs. Notifications queue a lookup by ID when the source supports reads. The lookup runs
 * outside the fallback lock. Write-only sources supply the records directly through their flows.
 *
 * @param originalRepo Handles mutations and publishes created, updated and deleted records.
 * @param scope Owns the subscriptions that mirror source changes.
 * @param fallback Stores records for subsequent fallback lookups.
 * @param idGetter Extracts the ID of each stored record.
 */
open class AutoRecacheWriteCRUDRepo<RegisteredObject, Id, InputObject> internal constructor(
    protected val originalRepo: WriteCRUDRepo<RegisteredObject, Id, InputObject>,
    protected val scope: CoroutineScope,
    private val fallback: FallbackStorage<Id, RegisteredObject>,
    protected val idGetter: (RegisteredObject) -> Id,
) : WriteCRUDRepo<RegisteredObject, Id, InputObject>, FallbackCacheRepo {
    /** Coordinate foreground calls and background jobs using a private fallback lock. */
    constructor(
        originalRepo: WriteCRUDRepo<RegisteredObject, Id, InputObject>,
        scope: CoroutineScope,
        kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
        idGetter: (RegisteredObject) -> Id,
    ) : this(
        originalRepo = originalRepo,
        scope = scope,
        fallback = FallbackStorage(storage = kvCache),
        idGetter = idGetter,
    )

    /** Original storage for subclasses. Direct access bypasses the fallback lock. */
    protected val kvCache: KeyValueRepo<Id, RegisteredObject> = fallback.storage

    /** Forward every actual deletion, including repeated deletions of a recreated ID. */
    override val deletedObjectsIdsFlow: Flow<Id>
        get() = originalRepo.deletedObjectsIdsFlow

    /** Forward each creation, including equal records created in separate calls. */
    override val newObjectsFlow: Flow<RegisteredObject>
        get() = originalRepo.newObjectsFlow

    /** Source updates in their original order, including consecutive equal records. */
    override val updatedObjectsFlow: Flow<RegisteredObject>
        get() = originalRepo.updatedObjectsFlow

    init {
        originalRepo.observeKeyChanges(
            scope = scope,
            idGetter = idGetter,
            store = fallback::put,
            evict = fallback::evict,
        )
    }

    /** Cache each updated record returned by the source and leave unreported IDs unchanged. */
    override suspend fun update(
        values: List<UpdatedValuePair<Id, InputObject>>
    ): List<RegisteredObject> = originalRepo.update(values).onEach {
        fallback.put(
            key = idGetter(it),
            value = it,
        )
    }

    /** Cache a returned record under its stored ID. A null result leaves the fallback unchanged. */
    override suspend fun update(
        id: Id,
        value: InputObject
    ): RegisteredObject? = originalRepo.update(id, value) ?.also {
        fallback.put(
            key = idGetter(it),
            value = it,
        )
    }

    /** Evict all requested IDs after the source deletion completes. */
    override suspend fun deleteById(ids: List<Id>) = originalRepo.deleteById(ids).also {
        fallback.writeBatch(keys = ids) {
            kvCache.unset(toUnset = ids)
        }
    }

    /** Store each created record under its assigned ID and return the source list. */
    override suspend fun create(values: List<InputObject>): List<RegisteredObject> = originalRepo.create(values).onEach {
        fallback.put(
            key = idGetter(it),
            value = it,
        )
    }

    /** Clear the fallback entries without mutating the source or cancelling subscriptions. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        fallback.clear()
    }
}
