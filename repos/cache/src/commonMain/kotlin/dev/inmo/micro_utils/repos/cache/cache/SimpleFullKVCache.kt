package dev.inmo.micro_utils.repos.cache.cache

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Forwards reads and notifications to [kvParent] and serializes batch writes and clears with
 * a mutex. The backing repository determines the ordering and retention of entries.
 *
 * @param kvParent Storage that retains all entries until removal, in memory by default.
 */
@Deprecated("This type of KV repos is obsolete and will be removed soon", ReplaceWith("MapKeyValueRepo<K, V>()", "dev.inmo.micro_utils.repos.MapKeyValueRepo"))

class SimpleFullKVCache<K, V>(
    private val kvParent: KeyValueRepo<K, V> = MapKeyValueRepo<K, V>()
) : FullKVCache<K, V>, KeyValueRepo<K, V> by kvParent {
    /** Coordinate delayed reads across wrappers sharing this cache and the same lock. */
    override val cacheRevision = CacheRevision()

    /** Serializes explicit mutations through this wrapper. */
    protected val syncMutex = Mutex()

    /** Write the entire batch before another synchronized mutation can begin. */
    override suspend fun set(toSet: Map<K, V>) {
        syncMutex.withLock {
            kvParent.set(toSet)
        }
    }

    /** Remove the requested keys from the backing repository under the same mutex as [set]. */
    override suspend fun unset(toUnset: List<K>) {
        syncMutex.withLock {
            kvParent.unset(toUnset)
        }
    }

    /** Clear the backing repository while excluding concurrent batch writes. */
    override suspend fun clear() {
        syncMutex.withLock {
            kvParent.clear()
        }
    }
}

/** Wrap [kvParent] in a [SimpleFullKVCache] without adding an eviction policy. */
@Deprecated("This type of KV repos is obsolete and will be removed soon", ReplaceWith("kvParent", "dev.inmo.micro_utils.repos.MapKeyValueRepo"))
inline fun <K, V> FullKVCache(
    kvParent: KeyValueRepo<K, V> = MapKeyValueRepo<K, V>()
) = SimpleFullKVCache<K, V>(kvParent)
