package dev.inmo.micro_utils.repos.cache.cache

/**
 * Cache that must retain every stored entry until it is explicitly replaced, removed or cleared.
 * Callers can use a complete snapshot for paging and counting without accounting for eviction.
 */
@Deprecated("This type of KV repos is obsolete and will be removed soon", ReplaceWith("KeyValueRepo<K, V>", "dev.inmo.micro_utils.repos.KeyValueRepo"))
interface FullKVCache<K, V> : KVCache<K, V> {
    /** Extension point for factories that produce caches without eviction. */
    companion object
}
