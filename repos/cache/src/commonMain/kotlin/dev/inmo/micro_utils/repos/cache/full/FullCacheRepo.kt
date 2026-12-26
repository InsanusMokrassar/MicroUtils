package dev.inmo.micro_utils.repos.cache.full

import dev.inmo.micro_utils.repos.cache.CacheRepo

/**
 * Uses storage large enough to retain the entire source collection without eviction. Loading
 * individual keys can still leave the cache incomplete. Readers that load keys on demand must
 * distinguish those entries from a full snapshot when answering collection queries.
 *
 * Readable wrappers reload the source on invalidation. A write-only wrapper may discard
 * cached entries or repopulate them if its delegate also supports reads.
 */
interface FullCacheRepo : CacheRepo
