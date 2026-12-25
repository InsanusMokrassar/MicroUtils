package full

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.annotations.OverrideRequireManualInvalidation
import dev.inmo.micro_utils.repos.cache.full.FullKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValuesCacheRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertSame

/** Verify recovery before any asynchronous notification can repair a failed update. */
class FullCacheRecoveryTests {
    /** The original failure must reach the caller even when the source change already succeeded. */
    private val failure = IllegalStateException("cache refresh failed")

    /** A lookup that started before failure may return its old value only to its original caller. */
    @Test
    fun delayedKeyCannotOverwriteRecoveredSnapshot() = runTest {
        val data = MapKeyValueRepo(map = mutableMapOf(1 to 10))
        val release = CompletableDeferred<Unit>()
        var failing = false
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Prevent an asynchronous refresh from hiding a stale fill. */
            override val onNewValue = emptyFlow<Pair<Int, Int>>()

            /** Capture the pending value, then fail the write's separate confirmation. */
            override suspend fun get(k: Int): Int? {
                if (failing) throw failure
                val value = data.get(k = k)
                release.await()
                return value
            }
        }
        val repo = FullKeyValueCacheRepo(
            kvRepo = source,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
        )
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            repo.get(k = 1)
        }
        failing = true
        assertSame(
            expected = failure,
            actual = assertFails {
                repo.set(toSet = mapOf(pair = 1 to 12))
            },
        )
        failing = false
        assertEquals(
            expected = data.getAll(),
            actual = repo.getAll(),
        )
        release.complete(value = Unit)
        pending.await()
        assertEquals(
            expected = 12,
            actual = repo.get(k = 1),
        )
    }

    /** Check both an empty snapshot and a formerly valid hit after a failed write confirmation. */
    @Test
    fun failedAssignmentConfirmationDisablesOldHitsAndCounts() = runTest {
        for (initial in listOf(
            emptyMap(),
            mapOf(pair = 1 to 1),
        )) {
            val data = MapKeyValueRepo(map = initial.toMutableMap())
            var fail = true
            val source = object : KeyValueRepo<Int, Int> by data {
                /** Fail only the read following the source assignment. */
                override suspend fun get(k: Int) = if (fail) throw failure else data.get(k = k)
            }
            val repo = FullKeyValueCacheRepo(
                kvRepo = source,
                kvCache = MapKeyValueRepo(),
                scope = backgroundScope,
                skipStartInvalidate = true,
            )
            repo.getAll()

            assertSame(
                expected = failure,
                actual = assertFails {
                    repo.set(toSet = mapOf(pair = 1 to 9))
                },
            )
            fail = false

            if (initial.isNotEmpty()) {
                assertEquals(
                    expected = 9,
                    actual = repo.get(k = 1),
                )
            }
            assertEquals(
                expected = 1L,
                actual = repo.count(),
            )
            assertEquals(
                expected = data.getAll(),
                actual = repo.getAll(),
            )
        }
    }

    /** Call contains first so a whole-map reload cannot hide a stale membership check. */
    @Test
    fun failedRemovalConfirmationRejectsCachedKey() = runTest {
        val data = MapKeyValueRepo(map = mutableMapOf(1 to 7))
        var fail = true
        val source = object : KeyValueRepo<Int, Int> by data {
            /** Reject the confirmation after the key has been removed. */
            override suspend fun contains(key: Int) = if (fail) throw failure else data.contains(key = key)
        }
        val repo = FullKeyValueCacheRepo(
            kvRepo = source,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
        )
        repo.getAll()

        assertSame(
            expected = failure,
            actual = assertFails {
                repo.unset(toUnset = listOf(element = 1))
            },
        )
        fail = false

        assertFalse(actual = repo.contains(key = 1))
        assertEquals(
            expected = data.getAll(),
            actual = repo.getAll(),
        )
    }

    /** A failed replacement leaves a truncated list and a missing key in the working cache. */
    @OptIn(OverrideRequireManualInvalidation::class)
    @Test
    fun failedListInstallationRejectsPartialContents() = runTest {
        val data = MapKeyValuesRepo(
            map = mutableMapOf(
                1 to (7..8).toMutableList(),
                2 to mutableListOf(9),
            ),
        )
        val storage = MapKeyValueRepo<Int, List<Int>>()
        var fail = false
        val cache = object : KeyValueRepo<Int, List<Int>> by storage {
            /** Interrupt the reload after writing just the first occurrence. */
            override suspend fun set(toSet: Map<Int, List<Int>>) {
                if (fail) {
                    storage.set(toSet = mapOf(pair = 1 to listOf(element = 7)))
                    throw failure
                }
                storage.set(toSet = toSet)
            }
        }
        val repo = FullKeyValuesCacheRepo(
            kvsRepo = data,
            kvCache = cache,
            scope = backgroundScope,
            skipStartInvalidate = true,
        )
        repo.getAll()

        fail = true
        assertSame(
            expected = failure,
            actual = assertFails {
                repo.invalidate()
            },
        )
        fail = false

        assertEquals(
            expected = data.getAll(k = 1),
            actual = repo.getAll(k = 1),
        )
        assertEquals(
            expected = data.getAll(),
            actual = repo.getAll(),
        )
        assertEquals(
            expected = data.getAll(),
            actual = storage.getAll(),
        )
    }

    /** A source-wide removal reloads under the existing write lock and can fail before clearing. */
    @Test
    fun failedRemovalReloadRejectsOldList() = runTest {
        val data = MapKeyValuesRepo(map = mutableMapOf(1 to (7..8).toMutableList()))
        var fail = false
        val source = object : KeyValuesRepo<Int, Int> by data {
            /** Preserve the old cache contents when the new source map is unavailable. */
            override suspend fun getAll(reverseLists: Boolean) = if (fail) {
                throw failure
            } else {
                data.getAll(reverseLists = reverseLists)
            }
        }
        val repo = FullKeyValuesCacheRepo(
            kvsRepo = source,
            kvCache = MapKeyValueRepo(),
            scope = backgroundScope,
            skipStartInvalidate = true,
        )
        repo.getAll()

        fail = true
        assertSame(
            expected = failure,
            actual = assertFails {
                repo.removeWithValue(v = 7)
            },
        )
        fail = false

        assertFalse(
            actual = repo.contains(
                k = 1,
                v = 7,
            ),
        )
        assertEquals(
            expected = data.getAll(),
            actual = repo.getAll(),
        )
    }

    /** A failed startup must release the initial lock without exposing old lists from storage. */
    @Test
    fun failedStartupRejectsExistingLists() = runTest {
        val data = MapKeyValuesRepo<Int, Int>()
        var fail = true
        val source = object : KeyValuesRepo<Int, Int> by data {
            /** Fail before the initial load can replace the existing cache. */
            override suspend fun getAll(reverseLists: Boolean) = if (fail) {
                throw failure
            } else {
                data.getAll(reverseLists = reverseLists)
            }
        }
        val repo = object : FullKeyValuesCacheRepo<Int, Int>(
            kvsRepo = source,
            kvCache = MapKeyValueRepo(map = mutableMapOf(1 to listOf(element = 7))),
            scope = backgroundScope,
            skipStartInvalidate = true,
            locker = SmartRWLocker(writeIsLocked = true),
        ) {
            /** Run startup synchronously so the test can observe the original failure. */
            suspend fun start() = initialInvalidate()
        }

        assertSame(
            expected = failure,
            actual = assertFails {
                repo.start()
            },
        )
        fail = false

        assertFalse(actual = repo.contains(k = 1))
        assertEquals(
            expected = data.getAll(),
            actual = repo.getAll(),
        )
    }
}
