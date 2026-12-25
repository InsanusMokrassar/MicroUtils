package dev.inmo.micro_utils.repos.cache.cache

/**
 * Coordinates pending fills across wrappers of the same [KVCache]. The wrappers must
 * also share their read/write lock so comparing the revision and filling the cache
 * happen in a single critical section.
 */
class CacheRevision {
    /** Advance under the cache write lock when a mutation or refresh invalidates earlier reads. */
    internal var current = 0L
}
