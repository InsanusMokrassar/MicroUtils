package dev.inmo.micro_utils.repos.cache.full.direct

import dev.inmo.micro_utils.repos.cache.full.FullCacheRepo

/**
 * Serves every read from the local snapshot under a shared [dev.inmo.micro_utils.coroutines.SmartRWLocker].
 * A missing entry stays a miss without a source lookup. Readers need an initial snapshot for
 * complete results and can reload it through [invalidate].
 *
 * Writers update the cache directly or through source notifications. With asynchronous
 * updates, a reader can still see a missing or stale entry after a write succeeds.
 */
interface DirectFullCacheRepo : FullCacheRepo {
}