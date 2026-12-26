package dev.inmo.micro_utils.repos.cache

import dev.inmo.micro_utils.repos.KeyValueRepo

/**
 * Track writes shared by a cache reader, its write delegate and background subscriptions.
 * Compare [revision] and apply a pending result under the same cache write lock.
 *
 * @param storage Backing repository. All mutations must go through this wrapper under the lock.
 */
open class RevisionedCache<Key, Value>(
    protected val storage: KeyValueRepo<Key, Value>,
) : KeyValueRepo<Key, Value> by storage {
    /** Every mutation invalidates earlier reads, including a replacement with the same key count. */
    var revision = 0L
        protected set

    /** Track assignments from writes, change notifications and individual cache misses. */
    override suspend fun set(toSet: Map<Key, Value>) {
        revision++
        storage.set(toSet = toSet)
    }

    /** A deletion must also prevent an older load from restoring the removed keys. */
    override suspend fun unset(toUnset: List<Key>) {
        revision++
        storage.unset(toUnset = toUnset)
    }

    /** Track value-based removals even when the cache contained no matching key yet. */
    override suspend fun unsetWithValues(toUnset: List<Value>) {
        revision++
        storage.unsetWithValues(toUnset = toUnset)
    }

    /** Reject pending reads even if the cache is already empty. */
    override suspend fun clear() {
        revision++
        storage.clear()
    }
}
