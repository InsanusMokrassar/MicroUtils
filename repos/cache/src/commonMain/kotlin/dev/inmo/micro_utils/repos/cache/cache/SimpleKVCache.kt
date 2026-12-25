package dev.inmo.micro_utils.repos.cache.cache

import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.cache.util.applyCacheBatch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Tracks keys in write order and evicts the oldest queued key when a write finds the queue full.
 * Reading a value leaves its position unchanged. A rewrite at capacity can evict another key
 * because eviction precedes removal of the rewritten key from the queue. Value-based removal
 * goes directly to the backing repository and can leave removed keys in the queue.
 *
 * @param cachedValuesCount Queue capacity for a positive limit. A zero limit still retains the last write.
 * @param kvParent Backing repository. Pre-existing entries stay outside the queue until written here.
 */
open class SimpleKVCache<K, V>(
    protected val cachedValuesCount: Int,
    private val kvParent: KeyValueRepo<K, V> = MapKeyValueRepo<K, V>()
) : KVCache<K, V>, KeyValueRepo<K, V> by kvParent {
    /** Coordinate delayed reads across wrappers sharing this cache and the same lock. */
    override val cacheRevision = CacheRevision()

    /** Keys written through [set], with the next eviction candidate at the front. */
    protected open val cacheQueue = ArrayDeque<K>(cachedValuesCount)
    /** Serializes changes to the queue and the corresponding backing entries. */
    protected val syncMutex = Mutex()

    /** Remove [toUnset] from the queue and storage. Callers must hold [syncMutex]. */
    protected suspend fun makeUnset(toUnset: List<K>) {
        cacheQueue.removeAll(toUnset)
        kvParent.unset(toUnset)
    }

    /**
     * Evict in write order and forward assignments in capacity-sized batches. Within one such
     * batch no newly assigned key can be evicted, so all evictions can precede the shared set.
     * A zero limit still retains the most recent entry.
     */
    override suspend fun set(toSet: Map<K, V>) {
        syncMutex.withLock {
            val limit = cachedValuesCount.coerceAtLeast(minimumValue = 1)
            for (entries in toSet.entries.asSequence().chunked(size = limit)) {
                val evicted = mutableListOf<K>()
                val assigned = mutableMapOf<K, V>()
                for ((key, value) in entries) {
                    if (cacheQueue.size >= limit) {
                        evicted.add(element = cacheQueue.removeFirst())
                    }
                    cacheQueue.remove(element = key)
                    cacheQueue.addLast(element = key)
                    assigned[key] = value
                }
                kvParent.applyCacheBatch(
                    toSet = assigned,
                    toUnset = evicted,
                )
            }
        }
    }

    /** Forget the requested keys in both the queue and the backing repository under one lock. */
    override suspend fun unset(toUnset: List<K>) {
        syncMutex.withLock { makeUnset(toUnset) }
    }

    /** Snapshot the queue before removing its keys so storage receives the full list of keys to delete. */
    override suspend fun clear() {
        syncMutex.withLock { makeUnset(cacheQueue.toList()) }
    }
}

/** Create a [SimpleKVCache] that evicts keys in write order once the queue reaches [cachedValuesCount]. */
inline fun <K, V> KVCache(
    cachedValuesCount: Int,
    kvParent: KeyValueRepo<K, V> = MapKeyValueRepo<K, V>()
) = SimpleKVCache<K, V>(cachedValuesCount, kvParent)
