package dev.inmo.micro_utils.repos.cache.full

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.cache.RevisionedCache
import dev.inmo.micro_utils.repos.cache.util.actualizeAll
import kotlinx.coroutines.yield

/**
 * Tracks mutations made by a full cache, including those made by its write delegate and
 * event collectors. Every mutation runs under the caller's [locker] write lock.
 *
 * @param storage Holds individual entries until the first complete load.
 * @param locker Coordinates access to [storage], [revision], [loaded] and [failed].
 * @param load Reads a complete source map. [read] calls it outside the cache lock.
 */
internal class FullCacheSnapshot<Key, Value>(
    storage: KeyValueRepo<Key, Value>,
    private val locker: SmartRWLocker,
    private val load: suspend () -> Map<Key, Value>,
) : RevisionedCache<Key, Value>(storage = storage) {
    /** True only after a whole map has been installed successfully. Read under [locker]. */
    var loaded = false
        private set

    /** A failed update can leave even previously cached keys stale until a full replacement. */
    private var failed = false

    /** Reject pending loads and all local hits while the caller holds the write lock. */
    fun invalidateLocked() {
        revision++
        loaded = false
        failed = true
    }

    /** Treat an untrusted value as a miss so the reader checks the source outside the lock. */
    override suspend fun get(k: Key): Value? = if (failed) null else storage.get(k = k)

    /** Ignore stale key membership after a failed removal or replacement. */
    override suspend fun contains(key: Key): Boolean = !failed && storage.contains(key = key)

    /**
     * Install [entries] under the caller's write lock. Startup and source-wide writes already
     * hold that lock and can omit [entries] to load in place. Only a successful install restores hits.
     */
    suspend fun refreshLocked(entries: Map<Key, Value>? = null) {
        invalidateLocked()
        storage.actualizeAll {
            entries ?: load()
        }
        failed = false
        loaded = true
    }

    /**
     * Query only the configured storage, so that even a cold page uses its ordering.
     * Discard a load that overlapped a write. The next attempt can reuse a complete
     * snapshot installed by another reader. Source reads never block cache writers.
     */
    suspend fun <T> read(
        forceRefresh: Boolean = false,
        query: suspend ReadKeyValueRepo<Key, Value>.() -> T,
    ): T {
        while (true) {
            val before = locker.withReadAcquire {
                if (loaded && !forceRefresh) return storage.query()
                revision
            }
            val entries = try {
                load()
            } catch (failure: Throwable) {
                locker.withWriteLock {
                    if (revision == before) invalidateLocked()
                }
                throw failure
            }
            locker.withWriteLock {
                if (revision == before) {
                    refreshLocked(entries = entries)
                    return storage.query()
                }
            }
            yield()
        }
    }

    /** Replace an existing snapshot even when a previous load was complete. */
    suspend fun refresh() {
        read(forceRefresh = true) {
            Unit
        }
    }
}
