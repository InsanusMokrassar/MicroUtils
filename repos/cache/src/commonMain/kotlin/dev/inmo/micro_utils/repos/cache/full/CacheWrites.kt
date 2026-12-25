package dev.inmo.micro_utils.repos.cache.full

import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.waitWriteUnlock
import dev.inmo.micro_utils.coroutines.withBatchWrite
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * Orders source mutations and their cache updates without holding a reader's lock while the
 * source publishes events. A subscriber may read the previous cached value until the mutation
 * completes. It must not recursively start another write on the same stripe.
 *
 * @param cacheLock Shared by readers, source event collectors and snapshot installation.
 * @param onCacheFailure Marks the cache untrusted under [cacheLock] when a source write
 * succeeds but confirming or storing its result fails.
 */
internal class CacheWrites(
    private val cacheLock: SmartRWLocker,
    private val onCacheFailure: (() -> Unit)? = null,
) {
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
     * Delegate key selection to [source]. A read through a fallback can identify unrelated
     * keys during an outage, so use local matches only to evict lists from [cache].
     */
    suspend fun <Key, Value> clearWithValue(
        source: KeyValuesRepo<Key, Value>,
        cache: KeyValueRepo<Key, List<Value>>,
        value: Value,
    ) {
        update(
            source = {
                source.clearWithValue(v = value)
            }
        ) {
            cache.unset(
                toUnset = cache.getAll().filterValues {
                    value in it
                }.keys.toList()
            )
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
    @OptIn(ExperimentalContracts::class)
    suspend inline fun update(
        keys: Collection<*> = emptyList<Any?>(),
        source: () -> Unit,
        cache: () -> Unit
    ) {
        contract {
            callsInPlace(source, InvocationKind.EXACTLY_ONCE)
            callsInPlace(cache, InvocationKind.EXACTLY_ONCE)
        }

        writers.withBatchWrite(keys = keys) {
            cacheLock.waitWriteUnlock()
            source()
            cacheLock.withWriteLock {
                try {
                    cache()
                } catch (failure: Throwable) {
                    onCacheFailure?.invoke()
                    throw failure
                }
            }
        }
    }
}
