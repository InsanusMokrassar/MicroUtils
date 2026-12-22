package full

import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests
import dev.inmo.micro_utils.repos.exposed.onetomany.ExposedKeyValuesRepo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Check the public SQLite-backed classes as well as the custom table used by the shared suite. */
class ExposedRepositoryRegressionTests {
    /** An isolated SQLite file for each test. */
    private val path = filename()

    /** Construct both tables in the same test database when comparing read behavior. */
    private val db = createDatabase(filename = path)

    /** The public repository uses the default implementation of set. */
    private fun publicRepo() = ExposedKeyValuesRepo(
        database = db,
        keyColumnAllocator = {
            text(name = "key")
        },
        valueColumnAllocator = {
            text(name = "value")
        },
        tableName = "pairs"
    )

    /** Dispose of the database created for the current test. */
    @AfterTest
    fun cleanUp() {
        File(path).delete()
    }

    /** R01. A matching key loses every associated value while unrelated keys survive. */
    @Test
    fun R01PublicRepoClearsWholeKeys() = runTest {
        val repo = publicRepo()
        val untouched = listOf(element = "z")
        repo.add(
            toAdd = mapOf(
                "a" to listOf(
                    "x",
                    "y"
                ),
                "b" to untouched
            )
        )
        repo.clearWithValue(v = "x")

        assertEquals(
            expected = mapOf(pair = "b" to untouched),
            actual = repo.getAll()
        )
    }

    /** R02. A replacement must work even if the number of rows stays constant. */
    @Test
    fun R02PublicRepoReplacesEqualLengthLists() = runTest {
        val repo = publicRepo()
        repo.add(toAdd = mapOf(pair = "a" to listOf(element = "old")))
        repo.set(toSet = mapOf(pair = "a" to listOf(element = "new")))

        assertEquals(
            expected = listOf(element = "new"),
            actual = repo.getAll(k = "a")
        )
    }

    /** R26. The reverse traversal includes an incomplete last page and reverses each list independently. */
    @Test
    fun R26ReverseValuesWithinEachKey() = runTest {
        val repos = listOf(
            publicRepo(),
            ExposedKeyValuesRepoTests.Repo(database = db)
        )
        for (repo in repos) {
            repo.add(
                toAdd = mapOf(
                    "a" to (1..5).map {
                        it.toString()
                    },
                    "b" to listOf(element = "6")
                )
            )
            val expected = repo.getAll(k = "a").reversed()

            assertEquals(
                expected = expected,
                actual = repo.getAll(
                    k = "a",
                    reversed = true
                )
            )
            assertEquals(
                expected = expected,
                actual = repo.getAll(reverseLists = true)["a"]
            )
            for (index in 0..3) {
                val page = repo.get(
                    k = "a",
                    pagination = Pagination(
                        page = index,
                        size = 2
                    ),
                    reversed = true
                )
                assertEquals(
                    expected = expected.drop(n = index * 2).take(n = 2),
                    actual = page.results
                )
                assertEquals(
                    expected = 5L,
                    actual = page.objectsNumber
                )
            }
        }
    }

    /** R32. Duplicate and absent IDs cannot generate extra deletion events. */
    @Test
    fun R32PublishEachActualDeletionOnce() = runTest {
        val repo = ExposedCRUDRepoTests.Repo(database = db)
        val id = repo.create(
            values = listOf(element = CommonCRUDRepoTests.New(data = "row"))
        ).single().id
        val deleted = mutableListOf<String>()
        val job = launch(
            context = Dispatchers.Unconfined,
            start = CoroutineStart.UNDISPATCHED
        ) {
            repo.deletedObjectsIdsFlow.toList(destination = deleted)
        }

        repo.deleteById(
            ids = listOf(
                id,
                id,
                "missing"
            )
        )
        repo.deleteById(ids = listOf(element = id))
        job.cancelAndJoin()

        assertEquals(
            expected = listOf(element = id),
            actual = deleted
        )
        assertFalse(actual = repo.contains(id = id))
    }

    /** R42. The public repository stores one row per value occurrence and drops the last empty key. */
    @Test
    fun R42PublicAddStoresEveryOccurrence() = runTest {
        val repo = publicRepo()
        repo.add(
            toAdd = mapOf(
                pair = "a" to listOf(
                    "x",
                    "x"
                )
            )
        )

        assertEquals(
            expected = listOf(
                "x",
                "x"
            ),
            actual = repo.getAll(k = "a")
        )
        repo.removeWithValue(v = "x")
        assertFalse(actual = repo.contains(k = "a"))
    }

    /** R42. Both SQL writers report the number of affected rows, even for equal values. */
    @Test
    fun R42SqlEventsCountEachOccurrence() = runTest {
        for (repo in listOf(
            publicRepo(),
            ExposedKeyValuesRepoTests.Repo(database = db)
        )) {
            val added = mutableListOf<Pair<String, String>>()
            val removed = mutableListOf<Pair<String, String>>()
            val additions = launch(context = Dispatchers.Unconfined) {
                repo.onNewValue.toList(destination = added)
            }
            val removals = launch(context = Dispatchers.Unconfined) {
                repo.onValueRemoved.toList(destination = removed)
            }
            val values = mapOf(
                pair = "key" to listOf(
                    "x",
                    "x",
                    "y",
                    "y"
                )
            )

            repo.set(toSet = values)
            repo.remove(toRemove = mapOf(pair = "key" to listOf(element = "x")))
            repo.removeWithValue(v = "y")
            additions.cancelAndJoin()
            removals.cancelAndJoin()

            val expected = values.getValue(key = "key").map {
                "key" to it
            }
            assertEquals(
                expected = expected,
                actual = added
            )
            assertEquals(
                expected = expected,
                actual = removed
            )
        }
    }

    /** R42. Shrinking two equal rows to one removes exactly one occurrence from the previous list. */
    @Test
    fun R42ReplacementReportsOnlyExcessOccurrences() = runTest {
        val repo = ExposedKeyValuesRepoTests.Repo(database = db)
        repo.set(
            toSet = mapOf(
                pair = "key" to listOf(
                    "x",
                    "x"
                )
            )
        )
        val removed = mutableListOf<Pair<String, String>>()
        val listener = launch(context = Dispatchers.Unconfined) {
            repo.onValueRemoved.toList(destination = removed)
        }
        repo.set(toSet = mapOf(pair = "key" to listOf(element = "x")))
        listener.cancelAndJoin()
        assertEquals(
            expected = listOf(element = "key" to "x"),
            actual = removed
        )
    }

    /** R43. Subscribers and callers see the same final object after a batch of replacements. */
    @Test
    fun R43RepeatedIdPublishesFinalObjectOnce() = runTest {
        val repo = ExposedCRUDRepoTests.Repo(database = db)
        val created = repo.create(
            values = listOf(element = CommonCRUDRepoTests.New(data = "old"))
        ).single()
        val events = mutableListOf<CommonCRUDRepoTests.Registered>()
        val job = launch(
            context = Dispatchers.Unconfined,
            start = CoroutineStart.UNDISPATCHED
        ) {
            repo.updatedObjectsFlow.toList(destination = events)
        }
        val updated = repo.update(
            values = listOf(
                created.id to CommonCRUDRepoTests.New(data = "one"),
                created.id to CommonCRUDRepoTests.New(data = "two")
            )
        )
        job.cancelAndJoin()

        val expected = listOf(element = created.copy(data = "two"))
        assertEquals(
            expected = expected,
            actual = updated
        )
        assertEquals(
            expected = expected,
            actual = events
        )
    }
}
