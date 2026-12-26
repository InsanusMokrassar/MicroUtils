package dev.inmo.micro_utils.repos.cache.cache

import dev.inmo.micro_utils.repos.*

/**
 * Local storage for key-based repository lookups. Implementations may evict entries to enforce
 * a capacity limit, so an absent entry gives no information about the source. Reads, counts and
 * change flows describe the entries retained by this cache.
 */
interface KVCache<K, V> : KeyValueRepo<K, V> {
    /**
     * Provide one stable revision when sharing a cache among multiple key-value wrappers.
     * The default gives each wrapper its own revision for single-wrapper implementations.
     */
    val cacheRevision: CacheRevision?
        get() = null

    /** Extension point for creating or configuring cache implementations. */
    companion object
}
