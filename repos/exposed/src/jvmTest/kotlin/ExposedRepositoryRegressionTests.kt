package full

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests
import dev.inmo.micro_utils.repos.exposed.onetomany.ExposedKeyValuesRepo
import dev.inmo.micro_utils.repos.transforms.kv.asKeyValueRepo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.sql.SQLException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** Check the public SQLite-backed classes as well as the custom table used by the shared suite. */
class ExposedRepositoryRegressionTests {
    /** An isolated SQLite file for each test. */
    private val path = filename()

    /** Construct both tables in the same test database when comparing read behavior. */
    private val db = createDatabase(filename = path)

    /** Use the public repository's default set implementation with a configurable event buffer. */
    private fun publicRepo(eventCapacity: Int = Int.MAX_VALUE) = ExposedKeyValuesRepo(
        database = db,
        keyColumnAllocator = {
            text(name = "key")
        },
        valueColumnAllocator = {
            text(name = "value")
        },
        tableName = "pairs",
        flowsExtraBufferCapacity = eventCapacity,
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

    /** Reading the page from the first removal must not prevent the writer from clearing later keys. */
    @Test
    fun removalSubscriberCanReadValuesDuringBatch() = runTest {
        val repo = publicRepo(eventCapacity = 1).asKeyValueRepo()
        val keys = (1..4).map {
            it.toString()
        }
        repo.set(
            toSet = keys.associateWith {
                listOf(element = it)
            },
        )
        val removed = mutableListOf<String>()
        val listener = launch(start = CoroutineStart.UNDISPATCHED) {
            repo.onValueRemoved.take(count = keys.size).collect { key ->
                val page = repo.values(pagination = FirstPagePagination(size = keys.size))
                assertEquals(
                    expected = emptyList(),
                    actual = page.results,
                )
                removed.add(element = key)
            }
        }

        withTimeout(timeMillis = 1000L) {
            repo.unset(toUnset = keys)
            listener.join()
        }
        assertEquals(
            expected = keys,
            actual = removed,
        )
    }

    /** Each key produces one assignment even if its list is longer than the source buffer. */
    @Test
    fun assignmentSubscriberCanReadFilteredKeysDuringBatch() = runTest {
        val repo = publicRepo(eventCapacity = 1).asKeyValueRepo()
        val values = List(size = 128) {
            "x$it"
        }
        val other = listOf(element = "y")
        val observed = mutableListOf<Pair<String, List<String>>>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.onNewValue.collect { change ->
                if (observed.isEmpty()) {
                    val page = repo.keys(
                        v = values,
                        pagination = FirstPagePagination(size = 2),
                    )
                    assertEquals(
                        expected = listOf(element = "a"),
                        actual = page.results,
                    )
                }
                observed.add(element = change)
            }
        }

        withTimeout(timeMillis = 1000L) {
            repo.set(
                toSet = mapOf(
                    "a" to values,
                    "b" to other,
                ),
            )
            testScheduler.runCurrent()
        }
        assertEquals(
            expected = listOf(
                "a" to values,
                "b" to other,
            ),
            actual = observed,
        )
    }

    /** A subscriber that reads a page during an oversized batch must receive every assignment. */
    @Test
    fun subscriberCanReadDuringManyAssignments() = runTest {
        val repo = publicRepo(eventCapacity = 1).asKeyValueRepo()
        val data = (1..129).associate {
            it.toString() to listOf(element = "x")
        }
        val observed = mutableListOf<Pair<String, List<String>>>()
        val listener = launch(start = CoroutineStart.UNDISPATCHED) {
            repo.onNewValue.take(count = data.size).collect {
                if (observed.isEmpty()) {
                    val page = repo.values(pagination = FirstPagePagination(size = 1))
                    assertEquals(
                        expected = data.size.toLong(),
                        actual = page.objectsNumber,
                    )
                }
                observed.add(element = it)
            }
        }
        withTimeout(timeMillis = 1000L) {
            repo.set(toSet = data)
            listener.join()
        }
        assertEquals(
            expected = data.toList(),
            actual = observed,
        )
    }

    /** Preserve each completed assignment with its stored values, even if the input contained repeats. */
    @Test
    fun adapterReportsStoredListsOncePerOperation() = runTest {
        for (source in listOf(
            publicRepo(eventCapacity = 1),
            ExposedKeyValuesRepoTests.Repo(database = db),
        )) {
            val repo = source.asKeyValueRepo()
            val first = listOf(element = "x")
            val next = listOf(
                "x",
                "y",
                "x",
            )
            val stored = next.distinct()
            repo.set(toSet = mapOf(pair = "a" to first))
            val assigned = mutableListOf<Pair<String, List<String>>>()
            val removed = mutableListOf<String>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                repo.onNewValue.toList(destination = assigned)
            }
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                repo.onValueRemoved.toList(destination = removed)
            }

            repo.set(toSet = mapOf(pair = "a" to next))
            source.set(toSet = mapOf(pair = "a" to next))
            source.add(toAdd = mapOf(pair = "a" to next))
            source.removeWithValue(v = "x")
            repo.unset(
                toUnset = listOf(
                    "a",
                    "a",
                    "missing",
                )
            )
            source.add(toAdd = mapOf(pair = "a" to first))
            source.clear(k = "missing")
            testScheduler.runCurrent()

            assertEquals(
                expected = listOf(
                    "a" to stored,
                    "a" to stored,
                    "a" to listOf(element = "y"),
                    "a" to first,
                ),
                actual = assigned,
            )
            assertEquals(
                expected = listOf(element = "a"),
                actual = removed,
            )
        }
    }

    /** A failed insert after a committed clear must report the deletion without a replacement. */
    @Test
    fun failedPublicReplacementPublishesOnlyCommittedChanges() = runTest {
        val source = publicRepo()
        val repo = source.asKeyValueRepo()
        repo.set(toSet = mapOf(pair = "a" to listOf(element = "x")))
        transaction(db = db) {
            exec(stmt = "CREATE TRIGGER reject_insert BEFORE INSERT ON pairs BEGIN SELECT RAISE(ABORT, 'rejected'); END")
        }
        val changes = mutableListOf<Map<String, List<String>?>>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            source.onListsChanged.toList(destination = changes)
        }

        assertFailsWith<SQLException> {
            repo.set(toSet = mapOf(pair = "a" to listOf(element = "y")))
        }
        testScheduler.runCurrent()
        assertNull(actual = repo.get(k = "a"))
        assertEquals(
            expected = listOf(element = mapOf<String, List<String>?>(pair = "a" to null)),
            actual = changes,
        )
    }

    /** A skipped insert cannot be mistaken for an equal assignment that required no SQL write. */
    @Test
    fun ignoredInsertDoesNotReportAnAssignment() = runTest {
        val source = publicRepo()
        val values = listOf(element = "x")
        source.add(toAdd = mapOf(pair = "a" to values))
        transaction(db = db) {
            exec(stmt = "CREATE TRIGGER skip_insert BEFORE INSERT ON pairs BEGIN SELECT RAISE(IGNORE); END")
        }
        val changes = mutableListOf<Map<String, List<String>?>>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            source.onListsChanged.toList(destination = changes)
        }
        source.set(
            toSet = mapOf(
                "a" to values,
                "b" to values,
            ),
        )
        testScheduler.runCurrent()
        assertEquals(
            expected = listOf(element = mapOf<String, List<String>?>(pair = "a" to values)),
            actual = changes,
        )
        assertFalse(actual = source.contains(k = "b"))
    }

    /** A key retained by a trigger is neither removed nor assigned by a clear. */
    @Test
    fun clearWithValueReportsOnlyChangedKeys() = runTest {
        for (source in listOf(
            publicRepo(),
            ExposedKeyValuesRepoTests.Repo(database = db),
        )) {
            val values = listOf(element = "x")
            source.add(
                toAdd = mapOf(
                    "a" to values,
                    "b" to values,
                ),
            )
            transaction(db = db) {
                exec(
                    stmt = "CREATE TRIGGER keep_${source.tableName} BEFORE DELETE ON ${source.tableName} " +
                        "WHEN OLD.${source.keyColumn.name} = 'a' BEGIN SELECT RAISE(IGNORE); END",
                )
            }
            val changes = mutableListOf<Map<String, List<String>?>>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                requireNotNull(value = source.onListsChanged).toList(destination = changes)
            }
            source.clearWithValue(v = "x")
            testScheduler.runCurrent()

            assertEquals(
                expected = mapOf(pair = "a" to values),
                actual = source.getAll(),
            )
            assertEquals(
                expected = listOf(element = mapOf<String, List<String>?>(pair = "b" to null)),
                actual = changes,
            )
        }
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

    /** SQLite triggers may skip individual rows or abort the whole batch. Only committed deletions count. */
    @Test
    fun deletionEventsExcludeSkippedAndRolledBackRows() = runTest {
        val repo = ExposedCRUDRepoTests.Repo(database = db)
        val (first, second, third, fourth) = repo.create(
            values = listOf(
                CommonCRUDRepoTests.New(data = "first"),
                CommonCRUDRepoTests.New(data = "second"),
                CommonCRUDRepoTests.New(data = "third"),
                CommonCRUDRepoTests.New(data = "fourth"),
            ),
        ).map {
            it.id
        }
        transaction(db = db) {
            exec(
                stmt = "CREATE TRIGGER skip_first BEFORE DELETE ON ${repo.tableName} " +
                    "WHEN OLD.data = 'first' BEGIN SELECT RAISE(IGNORE); END",
            )
        }
        val deleted = mutableListOf<String>()
        backgroundScope.launch(context = Dispatchers.Unconfined) {
            repo.deletedObjectsIdsFlow.toList(destination = deleted)
        }

        repo.deleteById(
            ids = listOf(
                third,
                first,
                second,
                third,
                "missing",
            ),
        )
        repo.deleteById(ids = listOf(element = first))
        val expected = listOf(
            third,
            second,
        )
        assertEquals(
            expected = expected,
            actual = deleted,
        )

        transaction(db = db) {
            exec(stmt = "DROP TRIGGER skip_first")
            exec(
                stmt = "CREATE TRIGGER abort_fourth BEFORE DELETE ON ${repo.tableName} " +
                    "WHEN OLD.data = 'fourth' BEGIN SELECT RAISE(ABORT, 'stop'); END",
            )
        }
        assertFailsWith<SQLException> {
            repo.deleteById(
                ids = listOf(
                    first,
                    fourth,
                ),
            )
        }
        assertEquals(
            expected = expected,
            actual = deleted,
        )
        assertEquals(
            expected = setOf(
                first,
                fourth,
            ),
            actual = repo.getAll().keys,
        )
    }

    /** Older tables can contain repeated pairs. Page and notify by first occurrence, delete all copies. */
    @Test
    fun legacyDuplicatesAreOneValueBeforePagingAndRemoval() = runTest {
        transaction(db = db) {
            exec(stmt = """CREATE TABLE pairs ("key" TEXT NOT NULL, "value" TEXT NOT NULL)""")
            exec(
                stmt = """INSERT INTO pairs VALUES ('a', 'z'), ('a', 'x'), ('a', 'z'),
                    ('a', 'y'), ('a', 'x'), ('b', 'z')""",
            )
        }
        val repo = publicRepo()
        val values = listOf(
            "z",
            "x",
            "y",
        )
        assertEquals(
            expected = mapOf(
                "a" to values,
                "b" to listOf(element = "z"),
            ),
            actual = repo.getAll(),
        )
        assertEquals(
            expected = values.reversed(),
            actual = repo.getAll(
                k = "a",
                reversed = true,
            ),
        )
        assertEquals(
            expected = 3L,
            actual = repo.count(k = "a"),
        )
        assertEquals(
            expected = 4L,
            actual = repo.count(),
        )

        for (reversed in listOf(
            false,
            true,
        )) {
            val page = repo.get(
                k = "a",
                pagination = Pagination(
                    page = 1,
                    size = 2,
                ),
                reversed = reversed,
            )
            assertEquals(
                expected = listOf(element = if (reversed) "z" else "y"),
                actual = page.results,
            )
            assertEquals(
                expected = 3L,
                actual = page.objectsNumber,
            )
        }

        val assigned = mutableListOf<Pair<String, List<String>>>()
        val removed = mutableListOf<Pair<String, String>>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            requireNotNull(value = repo.onListAssigned).toList(destination = assigned)
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.onValueRemoved.toList(destination = removed)
        }
        repo.add(toAdd = mapOf(pair = "a" to values + "w"))
        repo.remove(toRemove = mapOf(pair = "a" to listOf(element = "z")))
        repo.removeWithValue(v = "x")
        testScheduler.runCurrent()

        val appended = values + "w"
        assertEquals(
            expected = listOf(
                "a" to appended,
                "a" to appended.drop(n = 1),
                "a" to appended.drop(n = 2),
            ),
            actual = assigned,
        )
        assertEquals(
            expected = listOf(
                "a" to "z",
                "a" to "x",
            ),
            actual = removed,
        )
        assertEquals(
            expected = 3L,
            actual = transaction(db = db) {
                repo.select(column = repo.keyColumn).count()
            },
        )
    }

    /** R42. Repeated additions insert one row per key and value in first-seen order. */
    @Test
    fun R42AddStoresEachPairOnce() = runTest {
        for (repo in listOf(
            publicRepo(),
            ExposedKeyValuesRepoTests.Repo(database = db),
        )) {
            val initial = listOf(
                "z",
                "x",
                "z",
            )
            val added = mutableListOf<Pair<String, String>>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                repo.onNewValue.toList(destination = added)
            }

            repo.add(toAdd = mapOf(pair = "a" to initial))
            repo.add(
                toAdd = mapOf(
                    "a" to initial + "y",
                    "b" to listOf(element = "z"),
                ),
            )
            testScheduler.runCurrent()

            assertEquals(
                expected = listOf(
                    "a" to "z",
                    "a" to "x",
                    "a" to "y",
                    "b" to "z",
                ),
                actual = added,
            )
            assertEquals(
                expected = initial.distinct() + "y",
                actual = repo.getAll(k = "a"),
            )
            assertEquals(
                expected = 4L,
                actual = transaction(db = db) {
                    repo.select(column = repo.keyColumn).count()
                },
            )
        }
    }

    /** R42. Both SQL writers store and report each pair once during replacement and removal. */
    @Test
    fun R42SqlEventsCountDistinctPairs() = runTest {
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
            assertEquals(
                expected = 2L,
                actual = transaction(db = db) {
                    repo.select(column = repo.keyColumn).count()
                },
            )
            repo.remove(toRemove = mapOf(pair = "key" to listOf(element = "x")))
            repo.removeWithValue(v = "y")
            additions.cancelAndJoin()
            removals.cancelAndJoin()

            val expected = values.getValue(key = "key").distinct().map {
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

    /** Direct SQL writes must invalidate the adapted key once, only when its final row disappears. */
    @Test
    fun removingLastValuesClearsKeysInBothSqlRepositories() = runTest {
        for (repo in listOf(
            publicRepo(),
            ExposedKeyValuesRepoTests.Repo(database = db),
        )) {
            val adapter = repo.asKeyValueRepo()
            repo.add(
                toAdd = mapOf(
                    "a" to listOf(
                        "x",
                        "x",
                    ),
                    "b" to listOf(
                        "x",
                        "y",
                    ),
                ),
            )
            val cleared = mutableListOf<String>()
            val removed = mutableListOf<String>()
            backgroundScope.launch(context = Dispatchers.Unconfined) {
                repo.onDataCleared.toList(destination = cleared)
            }
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                adapter.onValueRemoved.toList(destination = removed)
            }

            repo.removeWithValue(v = "x")
            assertEquals(
                expected = listOf(element = "a"),
                actual = cleared,
            )
            assertEquals(
                expected = listOf(element = "y"),
                actual = adapter.get(k = "b"),
            )
            assertNull(actual = adapter.get(k = "a"))

            val last = listOf(element = "y")
            repo.remove(
                toRemove = mapOf(
                    "b" to last,
                    "missing" to last,
                ),
            )
            repo.remove(toRemove = mapOf(pair = "b" to last))
            testScheduler.runCurrent()
            assertEquals(
                expected = listOf(
                    "a",
                    "b",
                ),
                actual = cleared,
            )
            assertEquals(
                expected = cleared,
                actual = removed,
            )
            assertFalse(actual = adapter.contains(key = "b"))
        }
    }

    /** The default SQL predicate combines keys with OR, which has a limited depth on SQLite. */
    @Test
    fun removingValuesAcrossManyKeysKeepsSurvivingLists() = runTest {
        val repo = ExposedKeyValuesRepoTests.Repo(database = db)
        val values = (0..1100).associate {
            it.toString() to listOf(element = "drop")
        }
        val survivors = (0..1100 step 101).associate {
            it.toString() to listOf(element = "keep")
        }
        repo.add(toAdd = values)
        repo.add(toAdd = survivors)
        val cleared = mutableListOf<String>()
        backgroundScope.launch(context = Dispatchers.Unconfined) {
            repo.onDataCleared.toList(destination = cleared)
        }

        repo.remove(toRemove = values)
        assertEquals(
            expected = (values.keys - survivors.keys).toList(),
            actual = cleared,
        )
        assertEquals(
            expected = survivors,
            actual = repo.getAll(),
        )
    }

    /** A transactional replacement preserves keys with new rows and rows retained by a trigger. */
    @Test
    fun emptyReplacementClearsOnlyPreviouslyPresentKeys() = runTest {
        val repo = ExposedKeyValuesRepoTests.Repo(database = db)
        val adapter = repo.asKeyValueRepo()
        repo.add(
            toAdd = mapOf(
                "a" to listOf(
                    "x",
                    "x",
                ),
                "b" to listOf(element = "y"),
                "kept" to listOf(element = "kept"),
            ),
        )
        transaction(db = db) {
            exec(
                stmt = "CREATE TRIGGER keep_row BEFORE DELETE ON ${repo.tableName} " +
                    "WHEN OLD.data = 'kept' BEGIN SELECT RAISE(IGNORE); END",
            )
        }
        val removed = mutableListOf<Pair<String, String>>()
        val cleared = mutableListOf<String>()
        backgroundScope.launch(context = Dispatchers.Unconfined) {
            repo.onValueRemoved.toList(destination = removed)
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            adapter.onValueRemoved.toList(destination = cleared)
        }

        adapter.set(
            toSet = mapOf(
                "a" to emptyList(),
                "b" to listOf(element = "z"),
                "kept" to emptyList(),
                "missing" to emptyList(),
            ),
        )
        testScheduler.runCurrent()

        assertEquals(
            expected = listOf(
                "a" to "x",
                "b" to "y",
            ),
            actual = removed,
        )
        assertEquals(
            expected = listOf(element = "a"),
            actual = cleared,
        )
        assertNull(actual = adapter.get(k = "a"))
        assertEquals(
            expected = listOf(element = "kept"),
            actual = adapter.get(k = "kept"),
        )
        assertEquals(
            expected = listOf(element = "z"),
            actual = adapter.get(k = "b"),
        )

        adapter.set(toSet = mapOf(pair = "b" to emptyList()))
        testScheduler.runCurrent()
        assertEquals(
            expected = listOf(
                "a",
                "b",
            ),
            actual = cleared,
        )
        assertNull(actual = adapter.get(k = "b"))
    }

    /** R42. Changing repetitions of a retained value only reports the distinct value that disappeared. */
    @Test
    fun R42ReplacementReportsOnlyLostValues() = runTest {
        val repo = ExposedKeyValuesRepoTests.Repo(database = db)
        repo.set(
            toSet = mapOf(
                pair = "key" to listOf(
                    "x",
                    "x",
                    "y",
                    "y",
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
            expected = listOf(element = "key" to "y"),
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
