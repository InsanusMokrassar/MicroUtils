package dev.inmo.micro_utils.repos.cache.fallback.crud

import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.WriteCRUDRepo
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import dev.inmo.micro_utils.repos.cache.fallback.FallbackStorage
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope

/**
 * Shares a fallback map between [AutoRecacheReadCRUDRepo] and [AutoRecacheWriteCRUDRepo].
 * Read failures can use cached records. Writes go to the source and update the map from both
 * their return values and source events. Failed writes propagate to the caller.
 *
 * @param originalRepo Handles reads and writes and publishes object changes.
 * @param scope Owns the refresh job and change subscriptions.
 * @param fallback Shares the fallback records between readers and writers.
 * @param recacheDelay Milliseconds to wait after each background refresh attempt.
 * @param actionWrapper Controls source reads requested by callers. Background refreshes bypass it.
 * @param idGetter Extracts the ID assigned to a stored record.
 */
open class AutoRecacheCRUDRepo<RegisteredObject, Id, InputObject> private constructor(
    originalRepo: CRUDRepo<RegisteredObject, Id, InputObject>,
    scope: CoroutineScope,
    fallback: FallbackStorage<Id, RegisteredObject>,
    recacheDelay: Long,
    actionWrapper: ActionWrapper,
    idGetter: (RegisteredObject) -> Id,
) : AutoRecacheReadCRUDRepo<RegisteredObject, Id>(
    originalRepo = originalRepo,
    scope = scope,
    fallback = fallback,
    recacheDelay = recacheDelay,
    actionWrapper = actionWrapper,
    idGetter = idGetter,
),
    WriteCRUDRepo<RegisteredObject, Id, InputObject> by AutoRecacheWriteCRUDRepo(
        originalRepo = originalRepo,
        scope = scope,
        fallback = fallback,
        idGetter = idGetter,
    ),
    CRUDRepo<RegisteredObject, Id, InputObject> {
    /** Share one fallback lock between reads, writes and source subscriptions. */
    constructor(
        originalRepo: CRUDRepo<RegisteredObject, Id, InputObject>,
        scope: CoroutineScope,
        kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds,
        actionWrapper: ActionWrapper = ActionWrapper.Direct,
        idGetter: (RegisteredObject) -> Id,
    ) : this(
        originalRepo = originalRepo,
        scope = scope,
        fallback = FallbackStorage(storage = kvCache),
        recacheDelay = recacheDelay,
        actionWrapper = actionWrapper,
        idGetter = idGetter,
    )

    /**
     * Apply [ActionWrapper.Timeouted] to foreground source reads. The refresh loop uses its own schedule.
     *
     * @param originalRepo Handles reads and writes and publishes object changes.
     * @param scope Owns the refresh job and change subscriptions.
     * @param originalCallTimeoutMillis Time limit in milliseconds for each wrapped source read.
     * @param kvCache Shares the fallback records between readers and writers.
     * @param recacheDelay Milliseconds to wait after each background refresh attempt.
     * @param idGetter Extracts the ID assigned to a stored record.
     */
    constructor(
        originalRepo: CRUDRepo<RegisteredObject, Id, InputObject>,
        scope: CoroutineScope,
        originalCallTimeoutMillis: Long,
        kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds,
        idGetter: (RegisteredObject) -> Id
    ) : this(originalRepo, scope, kvCache, recacheDelay, ActionWrapper.Timeouted(originalCallTimeoutMillis), idGetter)
}
