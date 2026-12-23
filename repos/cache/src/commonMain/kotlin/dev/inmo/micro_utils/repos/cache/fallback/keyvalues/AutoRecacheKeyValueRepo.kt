package dev.inmo.micro_utils.repos.cache.fallback.keyvalues

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import dev.inmo.micro_utils.repos.cache.util.observeKeyChanges
import dev.inmo.micro_utils.repos.cache.util.refreshCacheKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds

/**
 * Shares fallback lists between a reader and writer. Source changes queue per-key reloads
 * that use the same mutex as periodic snapshots. An event arriving during a snapshot can
 * therefore refresh the affected list once that snapshot has been installed. Writes still
 * require a successful source call.
 *
 * @param kvsRepo Supplies lists, handles writes and publishes changed keys.
 * @param scope Owns the periodic refresh, subscriptions and per-key refresh worker.
 * @param kvCache Holds the ordered lists shared by the read and write delegates.
 * @param recacheDelay Milliseconds to wait after each background refresh attempt.
 * @param actionWrapper Controls source reads requested by callers. Background refreshes bypass it.
 */
@Suppress("DEPRECATION")
open class AutoRecacheKeyValuesRepo<Id, RegisteredObject>(
    protected val kvsRepo: KeyValuesRepo<Id, RegisteredObject>,
    scope: CoroutineScope,
    kvCache: KeyValueRepo<Id, List<RegisteredObject>> = MapKeyValueRepo(),
    recacheDelay: Long = 60.seconds.inWholeMilliseconds,
    actionWrapper: ActionWrapper = ActionWrapper.Direct
) : AutoRecacheReadKeyValuesRepo<Id, RegisteredObject> (
    kvsRepo,
    scope,
    kvCache,
    recacheDelay,
    actionWrapper
),
    WriteKeyValuesRepo<Id, RegisteredObject> by AutoRecacheWriteKeyValuesRepo(kvsRepo, scope, kvCache, observeChanges = false),
    KeyValuesRepo<Id, RegisteredObject> {

    init {
        kvsRepo.observeKeyChanges(scope = scope) { key ->
            refreshMutex.withLock {
                kvsRepo.refreshCacheKey(
                    key = key,
                    cache = kvCache,
                )
            }
        }
    }

    /**
     * Apply [ActionWrapper.Timeouted] to foreground source reads. The refresh loop uses its own schedule.
     *
     * @param originalRepo Supplies lists, handles writes and publishes changed keys.
     * @param scope Owns the periodic refresh, subscriptions and per-key refresh worker.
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

    /**
     * Repeatedly page matching keys through this reader and clear each entire list, including
     * all values that share a key with [v].
     */
    override suspend fun clearWithValue(v: RegisteredObject) {
        super.clearWithValue(v)
    }
}
