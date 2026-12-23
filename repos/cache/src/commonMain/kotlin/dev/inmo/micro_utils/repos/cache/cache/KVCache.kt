package dev.inmo.micro_utils.repos.cache.cache

import dev.inmo.micro_utils.repos.*

/**
 * Local storage for key-based repository lookups. Implementations may evict entries to enforce
 * a capacity limit, so an absent entry gives no information about the source. Reads, counts and
 * change flows describe the entries retained by this cache.
 */
interface KVCache<K, V> : KeyValueRepo<K, V> {
    /** Extension point for creating or configuring cache implementations. */
    companion object
}
