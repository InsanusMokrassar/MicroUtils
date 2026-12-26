package dev.inmo.micro_utils.repos.cache

/**
 * Prefer a successful source read, including an empty result or an absent key. On read failure,
 * use the latest available cache, which can be incomplete or stale. Refresh cached records from
 * successful reads or source snapshots. Writers must apply changes to the source before mirroring
 * them locally. A cache update alone cannot stand in for a failed source write.
 */
interface FallbackCacheRepo : CacheRepo
