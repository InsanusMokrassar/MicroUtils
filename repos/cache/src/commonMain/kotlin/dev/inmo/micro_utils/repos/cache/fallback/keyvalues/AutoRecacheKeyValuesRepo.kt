package dev.inmo.micro_utils.repos.cache.fallback.keyvalues

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import dev.inmo.micro_utils.repos.cache.fallback.FallbackStorage
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import dev.inmo.micro_utils.repos.cache.util.refreshCacheKeys
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.withLock

/**
 * Shares fallback lists between a reader and writer. Source changes queue batched reloads
 * that use the same mutex as periodic snapshots. An event arriving during a snapshot can
 * therefore refresh the affected list once that snapshot has been installed. Writes still
 * require a successful source call. For [clearWithValue], the source selects the keys to
 * delete. The writer then evicts matching fallback lists without using them to select source keys.
 *
 * @param kvsRepo Supplies lists, handles writes and publishes changed keys.
 * @param scope Owns the periodic refresh, subscriptions and batch refresh worker.
 * @param fallback Holds the ordered lists shared by the read and write delegates.
 * @param recacheDelay Milliseconds to wait after each background refresh attempt.
 * @param actionWrapper Controls source reads requested by callers. Background refreshes bypass it.
 */
@Suppress("DEPRECATION")
open class AutoRecacheKeyValuesRepo<Id, RegisteredObject> private constructor(
    protected val kvsRepo: KeyValuesRepo<Id, RegisteredObject>,
    scope: CoroutineScope,
    fallback: FallbackStorage<Id, List<RegisteredObject>>,
    recacheDelay: Long,
    actionWrapper: ActionWrapper,
) : AutoRecacheReadKeyValuesRepo<Id, RegisteredObject>(
    originalRepo = kvsRepo,
    scope = scope,
    fallback = fallback,
    recacheDelay = recacheDelay,
    actionWrapper = actionWrapper,
),
    WriteKeyValuesRepo<Id, RegisteredObject> by AutoRecacheWriteKeyValuesRepo(
        originalRepo = kvsRepo,
        scope = scope,
        fallback = fallback,
        observeChanges = false,
    ),
    KeyValuesRepo<Id, RegisteredObject> {
    /** Share one fallback lock between reads, writes and source subscriptions. */
    constructor(
        kvsRepo: KeyValuesRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        kvCache: KeyValueRepo<Id, List<RegisteredObject>> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds,
        actionWrapper: ActionWrapper = ActionWrapper.Direct,
    ) : this(
        kvsRepo = kvsRepo,
        scope = scope,
        fallback = FallbackStorage(storage = kvCache),
        recacheDelay = recacheDelay,
        actionWrapper = actionWrapper,
    )

    init {
        kvsRepo.observeKeyChanges(scope = scope) { keys ->
            refreshMutex.withLock {
                fallback.writeBatch(keys = keys) {
                    kvsRepo.refreshCacheKeys(
                        keys = keys,
                        cache = kvCache,
                        background = true,
                    )
                }
            }
        }
    }

    /**
     * Apply [ActionWrapper.Timeouted] to foreground source reads. The refresh loop uses its own schedule.
     *
     * @param originalRepo Supplies lists, handles writes and publishes changed keys.
     * @param scope Owns the periodic refresh, subscriptions and batch refresh worker.
     * @param originalCallTimeoutMillis Time limit in milliseconds for each wrapped source read.
     * @param kvCache Holds the ordered lists shared by the read and write delegates.
     * @param recacheDelay Milliseconds to wait after each background refresh attempt.
     */
    constructor(
        originalRepo: KeyValuesRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        originalCallTimeoutMillis: Long,
        kvCache: KeyValueRepo<Id, List<RegisteredObject>> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds
    ) : this(originalRepo, scope, kvCache, recacheDelay, ActionWrapper.Timeouted(originalCallTimeoutMillis))
}
