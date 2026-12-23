package dev.inmo.micro_utils.repos.cache

/**
 * Cache that can hold a subset of the source entries. For a cached lookup, serve a hit locally
 * and consult the source on a miss. Retain successfully loaded entries for later reads.
 * Queries that require more data than the cache holds must still cover the source collection.
 * Writers can maintain entries directly or by observing source changes.
 */
interface CommonCacheRepo : CacheRepo
