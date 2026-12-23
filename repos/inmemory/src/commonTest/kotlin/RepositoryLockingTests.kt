package full

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.transforms.kv.KeyValueFromKeyValuesRepo
import dev.inmo.micro_utils.repos.transforms.kvs.KeyValuesFromKeyValueRepo
import dev.inmo.micro_utils.repos.versions.KeyValueBasedVersionsRepoProxy
import dev.inmo.micro_utils.repos.versions.StandardVersionsRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Reproduce interleavings at suspension points without depending on thread scheduling. */
class RepositoryLockingTests {
    /** A second migration must see the first one's progress. Another table can proceed independently. */
    @Test
    fun tableMigrationIsSerialized() = runTest {
        val versions = MapKeyValueRepo<String, Int>()
        val repo = StandardVersionsRepo(
            proxy = KeyValueBasedVersionsRepoProxy(
                keyValueStore = versions,
                database = Unit
            )
        )
        val resume = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            repo.setTableVersion(
                tableName = "records",
                version = 1,
                onCreate = {
                    resume.await()
                }
            )
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            repo.setTableVersion(
                tableName = "records",
                version = 2,
                onCreate = {
                    error("Duplicate creation")
                },
                onUpdate = { from, _ ->
                    assertEquals(
                        expected = 1,
                        actual = from
                    )
                }
            )
        }
        try {
            assertFalse(actual = second.isCompleted)
            withTimeout(timeMillis = 1000L) {
                repo.setTableVersion(
                    tableName = "independent",
                    version = 1
                )
            }
        } finally {
            resume.complete(value = Unit)
        }
        first.join()
        second.join()
        assertEquals(
            expected = 2,
            actual = versions.get(k = "records")
        )
    }

    /** Cancelling a suspended conversion frees both its key and the global lock for a later batch. */
    @Test
    fun cancelledWriterReleasesStripe() = runTest {
        val source = MapKeyValueRepo<Int, List<Int>>()
        val repo = KeyValuesFromKeyValueRepo<Int, Int, List<Int>>(
            original = source,
            listToValuesIterable = {
                if (it.first() == 1) awaitCancellation()
                it
            }
        )
        val writer = launch(start = CoroutineStart.UNDISPATCHED) {
            repo.add(toAdd = mapOf(pair = 1 to listOf(element = 1)))
        }
        writer.cancelAndJoin()
        withTimeout(timeMillis = 1000L) {
            repo.set(
                toSet = mapOf(
                    1 to listOf(element = 2),
                    257 to listOf(element = 3)
                )
            )
            repo.removeWithValue(v = 3)
            repo.clearWithValue(v = 2)
        }
        assertTrue(actual = source.getAll().isEmpty())
    }

    /** A paused conversion must not lose a concurrent append, even when a global scan is queued. */
    @Test
    fun appendsPreserveBothOccurrences() = runTest {
        val source = MapKeyValueRepo<Int, List<Int>>()
        val resume = CompletableDeferred<Unit>()
        val repo = KeyValuesFromKeyValueRepo<Int, Int, List<Int>>(
            original = source,
            listToValuesIterable = {
                if (it == listOf(element = 1)) resume.await()
                it
            }
        )
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            repo.add(toAdd = mapOf(pair = 1 to listOf(element = 1)))
        }
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            repo.add(toAdd = mapOf(pair = 1 to listOf(element = 2)))
        }
        val scan = launch(start = CoroutineStart.UNDISPATCHED) {
            repo.removeWithValue(v = 99)
        }
        resume.complete(value = Unit)
        first.join()
        second.join()
        scan.join()
        assertEquals(
            expected = listOf(
                1,
                2
            ),
            actual = source.get(k = 1)
        )
    }

    /** During page assembly a clear must wait until the selected keys have been resolved. */
    @Test
    fun pagesKeepTheirSelectedKeys() = runTest {
        val resume = CompletableDeferred<Unit>()
        val source = MapKeyValuesRepo(map = mutableMapOf(1 to mutableListOf(7)))
        val slow = object : KeyValuesRepo<Int, Int> by source {
            /** Pause just after page selection. */
            override suspend fun getAll(
                k: Int,
                reversed: Boolean
            ): List<Int> {
                resume.await()
                return source.getAll(
                    k = k,
                    reversed = reversed
                )
            }
        }
        val repo = KeyValueFromKeyValuesRepo(original = slow)
        val page = async(start = CoroutineStart.UNDISPATCHED) {
            repo.values(pagination = FirstPagePagination(size = 1))
        }
        val clear = launch(start = CoroutineStart.UNDISPATCHED) {
            repo.clear()
        }
        resume.complete(value = Unit)
        assertEquals(
            expected = listOf(element = 7),
            actual = page.await().results.single()
        )
        clear.join()
        assertFalse(actual = repo.contains(key = 1))
    }
}
