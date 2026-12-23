package dev.inmo.micro_utils.repos.cache.fallback.crud

import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.WriteCRUDRepo
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Duration.Companion.seconds

/**
 * Shares a fallback map between [AutoRecacheReadCRUDRepo] and [AutoRecacheWriteCRUDRepo].
 * Read failures can use cached records. Writes go to the source and update the map from both
 * their return values and source events. Failed writes propagate to the caller.
 *
 * @param originalRepo Handles reads and writes and publishes object changes.
 * @param scope Owns the refresh job and change subscriptions.
 * @param kvCache Shares the fallback records between readers and writers.
 * @param recacheDelay Milliseconds to wait after each background refresh attempt.
 * @param actionWrapper Controls source reads requested by callers. Background refreshes bypass it.
 * @param idGetter Extracts the ID assigned to a stored record.
 */
open class AutoRecacheCRUDRepo<RegisteredObject, Id, InputObject>(
    originalRepo: CRUDRepo<RegisteredObject, Id, InputObject>,
    scope: CoroutineScope,
    kvCache: KeyValueRepo<Id, RegisteredObject> = MapKeyValueRepo(),
    recacheDelay: Long = 60.seconds.inWholeMilliseconds,
    actionWrapper: ActionWrapper = ActionWrapper.Direct,
    idGetter: (RegisteredObject) -> Id
) : AutoRecacheReadCRUDRepo<RegisteredObject, Id>(
    originalRepo,
    scope,
    kvCache,
    recacheDelay,
    actionWrapper,
    idGetter
),
    WriteCRUDRepo<RegisteredObject, Id, InputObject> by AutoRecacheWriteCRUDRepo(originalRepo, scope, kvCache, idGetter),
    CRUDRepo<RegisteredObject, Id, InputObject> {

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
