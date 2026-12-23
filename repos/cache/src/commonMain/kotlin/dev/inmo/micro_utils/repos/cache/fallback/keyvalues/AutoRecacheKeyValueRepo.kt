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

/** Keep the fallback current through per-key source notifications and periodic full refreshes in [scope]. */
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
    WriteKeyValuesRepo<Id, RegisteredObject> by AutoRecacheWriteKeyValuesRepo(
        originalRepo = kvsRepo,
        scope = scope,
        kvCache = kvCache,
        observeChanges = false,
    ),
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

    constructor(
        originalRepo: KeyValuesRepo<Id, RegisteredObject>,
        scope: CoroutineScope,
        originalCallTimeoutMillis: Long,
        kvCache: KeyValueRepo<Id, List<RegisteredObject>> = MapKeyValueRepo(),
        recacheDelay: Long = 60.seconds.inWholeMilliseconds
    ) : this(originalRepo, scope, kvCache, recacheDelay, ActionWrapper.Timeouted(originalCallTimeoutMillis))

    override suspend fun clearWithValue(v: RegisteredObject) {
        super.clearWithValue(v)
    }
}
