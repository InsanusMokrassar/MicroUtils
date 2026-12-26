import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.repos.cache.InvalidatableRepo
import dev.inmo.micro_utils.repos.cache.cache.SimpleKVCache
import dev.inmo.micro_utils.repos.set
import kotlinx.coroutines.CoroutineScope
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Provides independent storage and a shared lock for a cache or a pair of cache delegates.
 *
 * @property source Empty backing repository for this case.
 * @property scope Owns just this cache's notifications and periodic refreshes.
 */
internal class CacheFixture<R, V>(
    val source: R,
    val scope: CoroutineScope,
) {
    /** Retain more entries than any shared example so eviction cannot affect full snapshots. */
    val cache = SimpleKVCache<String, V>(cachedValuesCount = 16)

    /** Both delegates must observe the same critical sections when accessing [cache]. */
    val locker = SmartRWLocker()

    /** A combined repository has one invalidator. Separate writers are checked before readers. */
    private val delegates = mutableListOf<InvalidatableRepo>()

    /** Keep both invalidators available after [combine] exposes only the repository operations. */
    fun <Read : InvalidatableRepo, Write : InvalidatableRepo> pair(
        reader: Read,
        writer: Write,
        combine: (Read, Write) -> R,
    ): R {
        delegates.add(element = writer)
        delegates.add(element = reader)
        return combine(reader, writer)
    }

    /**
     * Check empty and populated invalidations against the source. Each delegate must discard
     * stale entries without changing the source. A reader may evict or reload the valid data.
     */
    suspend fun checkInvalidation(
        repo: R,
        seed: suspend R.() -> Unit,
        entries: suspend R.() -> Map<String, V>,
    ) {
        val invalidators = delegates.ifEmpty {
            listOf(element = repo as InvalidatableRepo)
        }
        for (target in invalidators) {
            target.invalidate()
            assertTrue(actual = source.entries().isEmpty())
            assertTrue(actual = cache.getAll().isEmpty())
        }

        source.seed()
        val expected = source.entries()
        for (target in invalidators) {
            cache.set(
                k = "stale",
                v = expected.values.first(),
            )
            target.invalidate()
            assertFalse(actual = cache.contains(key = "stale"))
            assertEquals(
                expected = expected,
                actual = source.entries(),
            )
        }
        assertEquals(
            expected = expected,
            actual = repo.entries(),
        )
    }
}
