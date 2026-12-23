package dev.inmo.micro_utils.repos.cache.full

import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.waitWriteUnlock
import dev.inmo.micro_utils.coroutines.withBatchWrite
import dev.inmo.micro_utils.coroutines.withWriteLock

/**
 * Orders source mutations and their cache updates without holding a reader's lock while the
 * source publishes events. A subscriber may read the previous cached value until the mutation
 * completes. It must not recursively start another write on the same stripe.
 *
 * @param cacheLock Shared by readers, source event collectors and snapshot installation.
 */
internal class CacheWrites(private val cacheLock: SmartRWLocker) {
    /** Serializes overlapping writes through this wrapper without blocking a collector's read. */
    private val writers = SmartKeyRWLocker<Int>()

    /** Serialize a source-wide change whose cache updates are performed solely by event collectors. */
    suspend inline fun updateSource(source: () -> Unit) {
        writers.withWriteLock {
            cacheLock.waitWriteUnlock()
            source()
        }
    }

    /**
     * Waits for initial loading, then changes the source before acquiring exclusive cache access.
     * A failed source write leaves the cache update to notifications from the source.
     *
     * @param keys A single known key allows concurrency. Omit for a repository-wide operation.
     * @param source Mutation that may publish any number of unbuffered events.
     * @param cache Cache work performed after the source returns successfully.
     */
    suspend inline fun update(
        keys: Collection<*> = emptyList<Any?>(),
        source: () -> Unit,
        cache: () -> Unit
    ) {
        writers.withBatchWrite(keys = keys) {
            cacheLock.waitWriteUnlock()
            source()
            cacheLock.withWriteLock(action = cache)
        }
    }
}
