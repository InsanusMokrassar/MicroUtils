package dev.inmo.micro_utils.repos.cache.fallback.crud

import dev.inmo.micro_utils.coroutines.subscribeSafelyWithoutExceptions
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.FallbackCacheRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.merge

/**
 * Writes to the source first and updates the fallback map with the returned records or removed
 * IDs. Separate collectors also apply changes reported by the source. A failure while updating
 * the fallback cannot roll back a completed source write.
 *
 * @param originalRepo Handles mutations and publishes created, updated and deleted records.
 * @param scope Owns the subscriptions that mirror source changes.
 * @param kvCache Stores records for subsequent fallback lookups.
 * @param idGetter Extracts the ID of each stored record.
 */
open class AutoRecacheWriteCRUDRepo<RegisteredObject, Id, InputObject>(
    protected val originalRepo: WriteCRUDRepo<RegisteredObject, Id, InputObject>,
    protected val scope: CoroutineScope,
    protected val kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
    protected val idGetter: (RegisteredObject) -> Id
) : WriteCRUDRepo<RegisteredObject, Id, InputObject>, FallbackCacheRepo {
    /** Source deletion IDs with consecutive equal IDs suppressed, even across separate deletions. */
    override val deletedObjectsIdsFlow: Flow<Id>
        get() = (originalRepo.deletedObjectsIdsFlow).distinctUntilChanged()
    /** Source creations with consecutive equal records suppressed. */
    override val newObjectsFlow: Flow<RegisteredObject>
        get() = (originalRepo.newObjectsFlow).distinctUntilChanged()
    /** Source updates in their original order, including consecutive equal records. */
    override val updatedObjectsFlow: Flow<RegisteredObject>
        get() = originalRepo.updatedObjectsFlow

    /** Listens to the original deletion flow so every reported ID can be evicted. */
    private val onRemovingUpdatesListeningJob = originalRepo.deletedObjectsIdsFlow.subscribeSafelyWithoutExceptions(scope) {
        kvCache.unset(it)
    }

    /** Merges source creations and updates and caches each record under its stored ID. */
    private val onNewAndUpdatedObjectsListeningJob = merge(
        originalRepo.newObjectsFlow,
        originalRepo.updatedObjectsFlow,
    ).subscribeSafelyWithoutExceptions(scope) {
        kvCache.set(idGetter(it), it)
    }

    /** Cache each updated record returned by the source and leave unreported IDs unchanged. */
    override suspend fun update(
        values: List<UpdatedValuePair<Id, InputObject>>
    ): List<RegisteredObject> = originalRepo.update(values).onEach {
        kvCache.set(idGetter(it), it)
    }

    /** Cache a returned record under its stored ID. A null result leaves the fallback unchanged. */
    override suspend fun update(
        id: Id,
        value: InputObject
    ): RegisteredObject? = originalRepo.update(id, value) ?.also {
        kvCache.set(idGetter(it), it)
    }

    /** Evict all requested IDs after the source deletion completes. */
    override suspend fun deleteById(ids: List<Id>) = originalRepo.deleteById(ids).also {
        kvCache.unset(ids)
    }

    /** Store each created record under its assigned ID and return the source list. */
    override suspend fun create(values: List<InputObject>): List<RegisteredObject> = originalRepo.create(values).onEach {
        kvCache.set(idGetter(it), it)
    }

    /** Clear the fallback entries without mutating the source or cancelling subscriptions. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        kvCache.clear()
    }
}
