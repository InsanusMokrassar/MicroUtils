package dev.inmo.micro_utils.repos.cache.fallback.keyvalue

import dev.inmo.micro_utils.coroutines.subscribeSafelyWithoutExceptions
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.FallbackCacheRepo
import dev.inmo.micro_utils.repos.cache.fallback.FallbackStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow

/**
 * Applies each mutation to the source before repeating it on the fallback map. Background
 * subscriptions also mirror source changes, including writes made outside this wrapper.
 *
 * @param originalRepo Accepts writes and publishes changed entries and removed keys.
 * @param scope Owns both source subscriptions.
 * @param fallback Stores the local copy used for fallback reads.
 */
open class AutoRecacheWriteKeyValueRepo<Id, RegisteredObject> internal constructor(
    protected val originalRepo: WriteKeyValueRepo<Id, RegisteredObject>,
    protected val scope: CoroutineScope,
    private val fallback: FallbackStorage<Id, RegisteredObject>,
) : WriteKeyValueRepo<Id, RegisteredObject>, FallbackCacheRepo {
    /** Coordinate foreground calls and background jobs using a private fallback lock. */
    constructor(
        originalRepo: WriteKeyValueRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
    ) : this(
        originalRepo = originalRepo,
        scope = scope,
        fallback = FallbackStorage(storage = kvCache),
    )

    /** Original storage for subclasses. Direct access bypasses the fallback lock. */
    protected val kvCache: KeyValueRepo<Id, RegisteredObject> = fallback.storage

    /** Keys deleted by the source, forwarded without a separate event for cache eviction. */
    override val onValueRemoved: Flow<Id>
        get() = originalRepo.onValueRemoved

    /** Assignments published by the source, including replacements. */
    override val onNewValue: Flow<Pair<Id, RegisteredObject>>
        get() = originalRepo.onNewValue

    /** Evicts fallback entries as source removals arrive. */
    private val onRemovingUpdatesListeningJob = originalRepo.onValueRemoved.subscribeSafelyWithoutExceptions(scope) {
        fallback.evict(key = it)
    }

    /** Stores each source assignment in the fallback map. */
    private val onNewAndUpdatedObjectsListeningJob = originalRepo.onNewValue.subscribeSafelyWithoutExceptions(scope) {
        fallback.put(
            key = it.first,
            value = it.second,
        )
    }

    /** Apply value-based removal to the source and then to the fallback map. */
    override suspend fun unsetWithValues(toUnset: List<RegisteredObject>) = originalRepo.unsetWithValues(
        toUnset
    ).also {
        fallback.write {
            kvCache.unsetWithValues(toUnset = toUnset)
        }
    }

    /** After source removal, evict all requested keys from the fallback map. */
    override suspend fun unset(toUnset: List<Id>) = originalRepo.unset(
        toUnset
    ).also {
        fallback.writeBatch(keys = toUnset) {
            kvCache.unset(toUnset = toUnset)
        }
    }

    /** Write the submitted pairs to the fallback map after the source accepts the batch. */
    override suspend fun set(toSet: Map<Id, RegisteredObject>) = originalRepo.set(
        toSet
    ).also {
        fallback.writeBatch(keys = toSet.keys) {
            kvCache.set(toSet = toSet)
        }
    }

    /** Clear the fallback entries without mutating the source or cancelling subscriptions. */
    @OverrideRequireManualInvalidation
    override suspend fun invalidate() {
        fallback.clear()
    }
}
