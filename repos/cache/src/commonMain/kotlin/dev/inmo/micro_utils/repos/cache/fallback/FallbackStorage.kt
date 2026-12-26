package dev.inmo.micro_utils.repos.cache.fallback

import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.lockerStripe
import dev.inmo.micro_utils.coroutines.withBatchWrite
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import dev.inmo.micro_utils.repos.cache.util.applyCacheBatch
import dev.inmo.micro_utils.repos.set

/**
 * Coordinates a fallback reader, its writer and their background jobs. Source writes run
 * outside these locks so an unbuffered source can keep delivering events. Different stripes
 * can reach the backing repository concurrently. It must synchronize its own shared storage.
 *
 * @param storage Fallback entries shared by the delegates of one wrapper.
 */
internal class FallbackStorage<K, V>(
    val storage: KeyValueRepo<K, V>,
) {
    /** One lock per stripe, with a global barrier for scans, batches and snapshot replacement. */
    private val locker = SmartKeyRWLocker<Int>()

    /** Inspect the cache without overlapping any writes, including updates to individual entries. */
    suspend inline fun <T> read(action: () -> T): T = locker.withReadAcquire(action = action)

    /** Read one entry while allowing writers on other stripes to proceed. */
    suspend inline fun <T> read(
        key: K,
        action: () -> T,
    ): T = locker.withReadAcquire(
        key = key.lockerStripe(),
        action = action,
    )

    /** Serialize a scan or replacement with all other cache operations. */
    suspend inline fun write(action: () -> Unit) = locker.withWriteLock(action = action)

    /** Serialize a local read-modify-write sequence with other users of the same stripe. */
    suspend inline fun write(
        key: K,
        action: () -> Unit,
    ) = locker.withWriteLock(
        key = key.lockerStripe(),
        action = action,
    )

    /** Use a stripe for a single key and one global lock for operations covering multiple keys. */
    suspend inline fun writeBatch(
        keys: Collection<K>,
        action: () -> Unit,
    ) = locker.withBatchWrite(
        keys = keys,
        action = action,
    )

    /** Apply an entire batch of assignments and removals under the same fallback lock. */
    suspend fun update(
        toSet: Map<K, V>,
        toUnset: List<K>,
    ) = writeBatch(keys = toSet.keys + toUnset) {
        storage.applyCacheBatch(
            toSet = toSet,
            toUnset = toUnset,
        )
    }

    /** Store a result page or a batch of returned records in one call, keeping the last value per ID. */
    suspend fun putAll(
        values: List<V>,
        idGetter: (V) -> K,
    ) {
        if (values.isEmpty()) return
        val entries = values.associateBy(keySelector = idGetter)
        writeBatch(keys = entries.keys) {
            storage.set(toSet = entries)
        }
    }

    /** Return the currently retained value for [key], or null when absent. */
    suspend fun get(key: K): V? = read(key = key) {
        storage.get(k = key)
    }

    /** Store one successful read or notification under its actual ID. */
    suspend fun put(
        key: K,
        value: V,
    ) = write(key = key) {
        storage.set(
            k = key,
            v = value,
        )
    }

    /** Evict a single entry after a miss or removal. */
    suspend fun evict(key: K) = write(key = key) {
        storage.unset(toUnset = listOf(element = key))
    }

    /** Clear and install a previously loaded snapshot without exposing the gap to readers. */
    suspend fun replace(snapshot: Map<K, V>) = write {
        storage.actualizeAll {
            snapshot
        }
    }

    /** Invalidate all entries and exclude updates throughout the clear. */
    suspend fun clear() = write {
        storage.clear()
    }
}
