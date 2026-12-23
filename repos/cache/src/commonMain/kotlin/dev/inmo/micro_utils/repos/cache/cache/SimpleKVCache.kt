package dev.inmo.micro_utils.repos.cache.cache

import dev.inmo.micro_utils.pagination.utils.getAllWithNextPaging
import dev.inmo.micro_utils.repos.*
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
    /** Keys written through [set], with the next eviction candidate at the front. */
    protected open val cacheQueue = ArrayDeque<K>(cachedValuesCount)
    /** Serializes changes to the queue and the corresponding backing entries. */
    protected val syncMutex = Mutex()

    /** Remove [toUnset] from the queue and storage. Callers must hold [syncMutex]. */
    protected suspend fun makeUnset(toUnset: List<K>) {
        cacheQueue.removeAll(toUnset)
        kvParent.unset(toUnset)
    }

    /** Write entries in map order. Evict if full before moving each written key to the queue's tail. */
    override suspend fun set(toSet: Map<K, V>) {
        syncMutex.withLock {
            for ((k, v) in toSet) {
                if (cacheQueue.size >= cachedValuesCount) {
                    cacheQueue.removeFirstOrNull() ?.let {
                        kvParent.unset(it)
                    }
                }
                do {
                    val removed = cacheQueue.remove(k)
                } while (removed)
                cacheQueue.addLast(k)
                kvParent.set(k, v)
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
