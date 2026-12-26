package dev.inmo.micro_utils.repos.cache.fallback.keyvalue

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.WriteKeyValueRepo
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import dev.inmo.micro_utils.repos.cache.fallback.FallbackStorage
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope

/**
 * Shares a local map between [AutoRecacheReadKeyValueRepo] and [AutoRecacheWriteKeyValueRepo].
 * Source failures during reads can fall back to the map. Writes update the source first and
 * propagate failures. Source events and periodic snapshots also refresh the map.
 *
 * @param kvRepo Supplies current entries and handles mutations.
 * @param scope Owns the periodic refresh job and change subscriptions.
 * @param fallback Shares fallback entries between readers and writers.
 * @param recacheDelay Milliseconds to wait after each background refresh attempt.
 * @param actionWrapper Controls source reads requested by callers. Background refreshes bypass it.
 * @param idGetter Reconstructs keys for values read from source pages.
 */
open class AutoRecacheKeyValueRepo<Id, RegisteredObject> private constructor(
    protected val kvRepo: KeyValueRepo<Id, RegisteredObject>,
    scope: CoroutineScope,
    fallback: FallbackStorage<Id, RegisteredObject>,
    recacheDelay: Long,
    actionWrapper: ActionWrapper,
    idGetter: (RegisteredObject) -> Id,
) : AutoRecacheReadKeyValueRepo<Id, RegisteredObject>(
    originalRepo = kvRepo,
    scope = scope,
    fallback = fallback,
    recacheDelay = recacheDelay,
    actionWrapper = actionWrapper,
    idGetter = idGetter,
),
    WriteKeyValueRepo<Id, RegisteredObject> by AutoRecacheWriteKeyValueRepo(
        originalRepo = kvRepo,
        scope = scope,
        fallback = fallback,
    ),
    KeyValueRepo<Id, RegisteredObject> {
    /** Share one fallback lock between reads, writes and source subscriptions. */
    constructor(
        kvRepo: KeyValueRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds,
        actionWrapper: ActionWrapper = ActionWrapper.Direct,
        idGetter: (RegisteredObject) -> Id,
    ) : this(
        kvRepo = kvRepo,
        scope = scope,
        fallback = FallbackStorage(storage = kvCache),
        recacheDelay = recacheDelay,
        actionWrapper = actionWrapper,
        idGetter = idGetter,
    )

    /**
     * Apply [ActionWrapper.Timeouted] to foreground source reads. The refresh loop uses its own schedule.
     *
     * @param originalRepo Supplies current entries and handles mutations.
     * @param scope Owns the periodic refresh job and change subscriptions.
     * @param originalCallTimeoutMillis Time limit in milliseconds for each wrapped source read.
     * @param kvCache Shares fallback entries between readers and writers.
     * @param recacheDelay Milliseconds to wait after each background refresh attempt.
     * @param idGetter Reconstructs keys for values read from source pages.
     */
    constructor(
        originalRepo: KeyValueRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        originalCallTimeoutMillis: Long,
        kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds,
        idGetter: (RegisteredObject) -> Id
    ) : this(originalRepo, scope, kvCache, recacheDelay, ActionWrapper.Timeouted(originalCallTimeoutMillis), idGetter)

    /** Remove entries matching the requested values in the source before removing them in the fallback. */
    override suspend fun unsetWithValues(toUnset: List<RegisteredObject>) = kvRepo.unsetWithValues(
        toUnset
    ).also {
        fallback.write {
            kvCache.unsetWithValues(toUnset = toUnset)
        }
    }

    /** Clear the local map only after the source clear completes. */
    override suspend fun clear() {
        kvRepo.clear()
        fallback.clear()
    }
}
