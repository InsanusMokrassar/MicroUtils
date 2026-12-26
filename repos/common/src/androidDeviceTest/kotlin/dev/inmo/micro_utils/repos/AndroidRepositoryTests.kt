package dev.inmo.micro_utils.repos

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteException
import androidx.test.platform.app.InstrumentationRegistry
import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.createPaginationResult
import dev.inmo.micro_utils.pagination.firstPageWithOneElementPagination
import dev.inmo.micro_utils.pagination.nextPage
import dev.inmo.micro_utils.repos.crud.AbstractMutableAndroidCRUDRepo
import dev.inmo.micro_utils.repos.keyvalue.keyValueStore
import dev.inmo.micro_utils.repos.onetomany.OneToManyAndroidRepo
import dev.inmo.micro_utils.repos.versions.versionsKeyValueRepo
import dev.inmo.micro_utils.repos.versions.versionsKeyValueRepoForSQL
import dev.inmo.micro_utils.repos.versions.versionsRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Exercises Android repository storage, pagination and events against SQLite and SharedPreferences. */
class AndroidRepositoryTests {
    /** Application context shared by the SQLite and preference fixtures. */
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Runs [block] against a fresh database and releases the file on failure or timeout. */
    private fun databaseTest(block: suspend CoroutineScope.(StandardSQLHelper) -> Unit) = runBlocking {
        val name = "repo-${UUID.randomUUID()}.db"
        val helper = StandardSQLHelper(
            context = context,
            name = name,
            useSharedPreferencesForVersions = true
        )

        try {
            withTimeout(timeMillis = 10_000L) {
                block(helper)
            }
        } finally {
            helper.sqlOpenHelper.close()
            context.deleteDatabase(name)
        }
    }

    /** Seeds preferences before the first store lookup so both values enter the initial cache. */
    private fun preferenceTest(block: suspend (KeyValueRepo<String, String>) -> Unit) = runBlocking {
        val name = "prefs-${UUID.randomUUID()}"
        val preferences = context.getSharedPreferences(
            name,
            Context.MODE_PRIVATE
        )
        preferences.edit().putString(
            "a",
            "x"
        ).putString(
            "b",
            "y"
        ).commit()

        try {
            withTimeout(timeMillis = 10_000L) {
                block(
                    context.keyValueStore(
                        name = name,
                        cacheValues = true
                    )
                )
            }
        } finally {
            preferences.edit().clear().commit()
        }
    }

    /** Uses the public JSON factory so a cursor or an unencoded key cannot pass as a stored ID. */
    private fun StandardSQLHelper.pairs() = OneToManyAndroidRepo(
        tableName = "pairs",
        keySerializer = String.serializer(),
        valueSerializer = String.serializer(),
        helper = sqlOpenHelper
    )

    /** Subscribes before the write and records synchronous emissions until cancellation. */
    private fun <T> CoroutineScope.record(
        flow: Flow<T>,
        events: MutableList<T>
    ) = launch(
        context = Dispatchers.Unconfined,
        start = CoroutineStart.UNDISPATCHED
    ) {
        flow.toList(destination = events)
    }

    /** Seeds the same sibling and unrelated key for whole-key and single-value deletion checks. */
    private suspend fun StandardSQLHelper.deletionFixture() = pairs().also { repo ->
        repo.add(
            "a" to listOf(
                "x",
                "y"
            ),
            "b" to listOf(element = "x"),
            "c" to listOf(element = "z")
        )
    }

    /** Clearing a match must drop every value at the matching keys and retain unrelated keys. */
    @Test
    fun R01_clearWithValueDropsEntireMatchingKeys() = databaseTest { helper ->
        val repo = helper.deletionFixture()
        val cleared = mutableListOf<String>()
        val collector = record(
            flow = repo.onDataCleared,
            events = cleared
        )

        repo.clearWithValue(v = "x")
        collector.cancelAndJoin()

        assertEquals(
            expected = mapOf(pair = "c" to listOf(element = "z")),
            actual = repo.getAll()
        )
        assertEquals(
            expected = listOf(
                "a",
                "b"
            ),
            actual = cleared.sorted()
        )
    }

    /** A failed insert after a successful insert must roll back the whole batch without events. */
    @Test
    fun R04_rejectedReplacementRollsBackAndPublishesNothing() = databaseTest { helper ->
        val repo = helper.pairs()
        val original = mapOf(
            "a" to listOf(element = "old"),
            "b" to listOf(element = "other")
        )
        repo.set(toSet = original)
        helper.sqlOpenHelper.writableDatabase.execSQL(
            """CREATE TRIGGER reject_pair BEFORE INSERT ON pairs WHEN NEW.value = '"rejected"'
                BEGIN SELECT RAISE(ABORT, 'rejected'); END"""
        )
        val inserted = mutableListOf<Pair<String, String>>()
        val cleared = mutableListOf<String>()
        val additions = record(
            flow = repo.onNewValue,
            events = inserted
        )
        val removals = record(
            flow = repo.onDataCleared,
            events = cleared
        )

        assertFailsWith<SQLiteException> {
            repo.set(
                "a" to listOf(element = "new"),
                "b" to listOf(element = "rejected")
            )
        }
        additions.cancelAndJoin()
        removals.cancelAndJoin()

        assertEquals(
            expected = original,
            actual = repo.getAll()
        )
        assertTrue(actual = inserted.isEmpty())
        assertTrue(actual = cleared.isEmpty())
    }

    /** Runs [block] with two database files and removes only the test table's version keys. */
    private fun versionTest(
        preferencesName: String = "AndroidSPStandardVersionsRepo",
        block: suspend (StandardSQLHelper, StandardSQLHelper, String, SharedPreferences) -> Unit
    ) = databaseTest { first ->
        val name = "other-${UUID.randomUUID()}.db"
        val second = StandardSQLHelper(
            context = context,
            name = name,
            useSharedPreferencesForVersions = true
        )
        val table = "person_${System.nanoTime()}"
        val preferences = context.getSharedPreferences(
            preferencesName,
            Context.MODE_PRIVATE
        )

        try {
            block(
                first,
                second,
                table,
                preferences
            )
        } finally {
            second.sqlOpenHelper.close()
            context.deleteDatabase(name)
            val editor = preferences.edit()
            for (key in preferences.all.keys) {
                if (key == table || key.endsWith(":$table")) {
                    editor.remove(key)
                }
            }
            editor.commit()
        }
    }

    /** Each database must create its own table once and remember its own version. */
    @Test
    fun R12_sharedPreferencesSeparateDatabaseVersions() = versionTest { first, second, table, preferences ->
        val created = mutableListOf<String>()

        for (helper in listOf(
            first,
            second,
            first,
            second
        )) {
            helper.versionsRepo.setTableVersion(
                tableName = table,
                version = 1,
                onCreate = {
                    writableDatabase.execSQL("CREATE TABLE $table(id INTEGER PRIMARY KEY)")
                    created.add(element = databaseName!!)
                }
            )
        }

        assertEquals(
            expected = listOf(
                first.sqlOpenHelper.databaseName,
                second.sqlOpenHelper.databaseName
            ),
            actual = created
        )
        assertFalse(actual = preferences.contains(table))
    }

    /** An empty database opened first must leave the legacy version for the existing table. */
    @Test
    fun R12_migrateExistingTableAfterOpeningEmptyDatabase() = versionTest { first, second, table, preferences ->
        first.sqlOpenHelper.writableDatabase.execSQL("CREATE TABLE $table(id INTEGER PRIMARY KEY)")
        preferences.edit().putInt(
            table,
            2
        ).commit()

        second.versionsRepo.setTableVersion(
            tableName = table,
            version = 1,
            onCreate = {
                writableDatabase.execSQL("CREATE TABLE $table(id INTEGER PRIMARY KEY)")
            }
        )
        assertEquals(
            expected = 2,
            actual = preferences.all[table]
        )

        first.versionsRepo.setTableVersion(
            tableName = table,
            version = 2,
            onCreate = { error("Existing table recreated") },
            onUpdate = { from, to -> error("Repeated migration $from -> $to") }
        )
        assertFalse(actual = preferences.contains(table))

        val updates = mutableListOf<Pair<Int, Int>>()
        for (helper in listOf(
            first,
            second
        )) {
            helper.sqlOpenHelper.close()
            val reopened = StandardSQLHelper(
                context = context,
                name = helper.sqlOpenHelper.databaseName!!,
                useSharedPreferencesForVersions = true
            )

            try {
                reopened.versionsRepo.setTableVersion(
                    tableName = table,
                    version = 3,
                    onCreate = { error("Missing version for $databaseName") },
                    onUpdate = { previous, next ->
                        writableDatabase.execSQL("ALTER TABLE $table ADD COLUMN v$next INTEGER")
                        updates.add(element = previous to next)
                    }
                )
            } finally {
                reopened.sqlOpenHelper.close()
            }
        }

        assertEquals(
            expected = listOf(
                2 to 3,
                1 to 2,
                2 to 3
            ),
            actual = updates
        )
    }

    /** All SQL preference factories share scoped versions and prefer them over legacy entries. */
    @Test
    fun R12_sqlFactoriesPreferDatabaseVersion() = versionTest(
        preferencesName = "SPVersionsRepo"
    ) { first, second, table, preferences ->
        first.sqlOpenHelper.writableDatabase.execSQL("CREATE TABLE $table(id INTEGER PRIMARY KEY)")
        preferences.edit().putInt(
            table,
            2
        ).commit()
        context.versionsKeyValueRepoForSQL(database = first.sqlOpenHelper).setTableVersion(
            tableName = table,
            version = 2,
            onCreate = { error("Existing table recreated") }
        )
        assertFalse(actual = preferences.contains(table))

        context.versionsKeyValueRepo(database = second.sqlOpenHelper).setTableVersion(
            tableName = table,
            version = 1,
            onCreate = {
                writableDatabase.execSQL("CREATE TABLE $table(id INTEGER PRIMARY KEY)")
            }
        )
        assertFalse(actual = preferences.contains(table))

        context.versionsKeyValueRepo(database = Unit).setTableVersion(
            tableName = table,
            version = 1
        )
        assertEquals(
            expected = 1,
            actual = preferences.all[table]
        )

        val updates = mutableListOf<Int>()
        versionsRepo(
            context = context,
            database = first.sqlOpenHelper
        ).setTableVersion(
            tableName = table,
            version = 3,
            onCreate = { error("Existing scoped version ignored") },
            onUpdate = { from, _ -> updates.add(element = from) }
        )
        assertEquals(
            expected = listOf(element = 2),
            actual = updates
        )
        assertEquals(
            expected = 1,
            actual = preferences.all[table]
        )
    }

    /** Successful preference deletion must invalidate cached reads before returning. */
    @Test
    fun R21_clearInvalidatesCachedValues() = preferenceTest { repo ->
        assertEquals(
            expected = "x",
            actual = repo.get(k = "a")
        )

        repo.clear()

        assertNull(actual = repo.get(k = "a"))
        assertNull(actual = repo.get(k = "b"))
        assertFalse(actual = repo.contains(key = "a"))
        assertTrue(actual = repo.getAll().isEmpty())
    }

    /** R25. Reverse the rows for one key before applying the SQLite limit. */
    @Test
    fun R25_reverseRowsOnAnUnevenPage() = databaseTest { helper ->
        val repo = helper.pairs()
        val values = (1..5).map {
            it.toString()
        }
        repo.set(
            k = "a",
            v = values
        )
        val page = FirstPagePagination(size = 2)
        assertEquals(
            expected = values.reversed().take(n = 2).createPaginationResult(
                pagination = page,
                commonObjectsNumber = 5
            ),
            actual = repo.get(
                k = "a",
                pagination = page,
                reversed = true
            )
        )
    }

    /** R25. Each preference value belongs to the corresponding key on a reverse page. */
    @Test
    fun R25_reversePreferenceKeysAndValues() = preferenceTest { repo ->
        repo.set(toSet = mapOf(pair = "c" to "z"))
        val page = FirstPagePagination(size = 2)
        val keys = repo.keys(
            pagination = page,
            reversed = true
        )
        val values = repo.values(
            pagination = page,
            reversed = true
        )

        assertEquals(
            expected = listOf(
                "c",
                "b"
            ),
            actual = keys.results
        )
        assertEquals(
            expected = listOf(
                "z",
                "y"
            ),
            actual = values.results
        )
        assertEquals(
            expected = 0,
            actual = keys.page
        )
        assertEquals(
            expected = 0,
            actual = values.page
        )
    }

    /** Forward and reverse page totals must count the selected distinct SQLite keys. */
    @Test
    fun R27_sqlitePagesUseDistinctMatchingKeyCounts() = databaseTest { helper ->
        val repo = helper.pairs()
        repo.add(
            "a" to listOf(
                "x",
                "y"
            ),
            "b" to listOf(element = "z")
        )
        val page = firstPageWithOneElementPagination

        for (reverse in listOf(
            false,
            true
        )) {
            val all = repo.keys(
                pagination = page,
                reversed = reverse
            )
            val matching = repo.keys(
                v = "x",
                pagination = page,
                reversed = reverse
            )

            assertEquals(
                expected = listOf(element = if (reverse) "b" else "a").createPaginationResult(
                    pagination = page,
                    commonObjectsNumber = 2
                ),
                actual = all
            )
            assertEquals(
                expected = listOf(element = "a").createPaginationResult(
                    pagination = page,
                    commonObjectsNumber = 1
                ),
                actual = matching
            )
        }
    }

    /** Reversing a preference filter must retain the sole match on page zero. */
    @Test
    fun R27_preferencesReverseOnlyMatchingKeys() = preferenceTest { repo ->
        val page = firstPageWithOneElementPagination
        assertEquals(
            expected = listOf(element = "a").createPaginationResult(
                pagination = page,
                commonObjectsNumber = 1
            ),
            actual = repo.keys(
                v = "x",
                pagination = page,
                reversed = true
            )
        )
    }

    /** Reproduce legacy rows with a sibling between two occurrences of the same pair. */
    private fun StandardSQLHelper.insertDuplicateRows() {
        sqlOpenHelper.writableDatabase.execSQL(
            """INSERT INTO pairs(id, value) VALUES ('"a"', '"x"'), ('"a"', '"y"'), ('"a"', '"x"')"""
        )
    }

    /** Checks physical storage independently of the distinct values returned by repository reads. */
    private fun StandardSQLHelper.pairRows() = DatabaseUtils.queryNumEntries(
        sqlOpenHelper.readableDatabase,
        "pairs"
    )

    /** Legacy rows count once per pair. Reverse pages use the first occurrence of each value. */
    @Test
    fun R28_legacyDuplicatesCountOnceBeforePagingAndReversal() = databaseTest { helper ->
        val repo = helper.pairs()
        helper.insertDuplicateRows()
        repo.add(
            k = "b",
            v = listOf(element = "x")
        )
        val second = firstPageWithOneElementPagination.nextPage()

        assertEquals(
            expected = 3L,
            actual = repo.count()
        )
        assertEquals(
            expected = 2L,
            actual = repo.count(k = "a")
        )
        assertEquals(
            expected = listOf(element = "y").createPaginationResult(
                pagination = second,
                commonObjectsNumber = 2
            ),
            actual = repo.get(
                k = "a",
                pagination = second
            )
        )
        assertEquals(
            expected = listOf(element = "x").createPaginationResult(
                pagination = second,
                commonObjectsNumber = 2
            ),
            actual = repo.get(
                k = "a",
                pagination = second,
                reversed = true
            )
        )
        assertEquals(
            expected = emptyList<String>().createPaginationResult(
                pagination = second.nextPage(),
                commonObjectsNumber = 2
            ),
            actual = repo.get(
                k = "a",
                pagination = second.nextPage()
            )
        )
    }

    /** Builds a single mutable document for CRUD page and repeated-update checks. */
    private fun StandardSQLHelper.documents(): CRUDRepo<String, String, String> {
        val database = sqlOpenHelper.writableDatabase
        database.execSQL("CREATE TABLE docs(_id INTEGER PRIMARY KEY, docid TEXT, data TEXT)")
        database.execSQL("INSERT INTO docs VALUES (1, 'a', 'old')")

        return object : AbstractMutableAndroidCRUDRepo<String, String, String>(helper = this) {
            /** Table containing the seeded document. */
            override val tableName = "docs"

            /** Public identifier distinct from the SQLite row ID. */
            override val idColumnName = "docid"

            /** Reads the stored document payload. */
            override suspend fun Cursor.toObject() = getString(columnName = "data")

            /** Reads the public identifier for ID pagination. */
            override suspend fun Cursor.toId() = getString(columnName = idColumnName)

            /** Updates only the payload, preserving the seeded identifier. */
            override suspend fun String.asContentValues(id: String?) = ContentValues().also { row ->
                row.put(
                    "data",
                    this
                )
            }
        }
    }

    /** Empty pages after the last row must retain the original request and table total. */
    @Test
    fun R29_emptyPagesKeepObjectAndIdTotals() = databaseTest { helper ->
        val repo = helper.documents()
        val page = firstPageWithOneElementPagination.nextPage()
        val expected = emptyList<String>().createPaginationResult(
            pagination = page,
            commonObjectsNumber = 1
        )

        assertEquals(
            expected = expected to expected,
            actual = repo.getByPagination(pagination = page) to repo.getIdsByPagination(pagination = page)
        )
    }

    /** Removing JSON-encoded matches leaves siblings and reports each affected key once. */
    @Test
    fun R31_removeWithValueDecodesKeysAndKeepsSiblings() = databaseTest { helper ->
        val repo = helper.deletionFixture()
        val removed = mutableListOf<Pair<String, String>>()
        val collector = record(
            flow = repo.onValueRemoved,
            events = removed
        )

        repo.removeWithValue(v = "x")
        collector.cancelAndJoin()

        assertEquals(
            expected = mapOf(
                "a" to listOf(element = "y"),
                "c" to listOf(element = "z")
            ),
            actual = repo.getAll()
        )
        assertEquals(
            expected = listOf(
                "a" to "x",
                "b" to "x"
            ),
            actual = removed.sortedBy {
                it.first
            }
        )
    }

    /** Adds skip existing pairs. A replacement clears its key and publishes each new value once. */
    @Test
    fun R42_addAndSetStoreAndEmitDistinctValuesPerKey() = databaseTest { helper ->
        val repo = helper.pairs()
        val inserted = mutableListOf<Pair<String, String>>()
        val cleared = mutableListOf<String>()
        val additions = record(
            flow = repo.onNewValue,
            events = inserted
        )
        val replacements = record(
            flow = repo.onDataCleared,
            events = cleared
        )

        repo.add(
            k = "a",
            v = listOf(
                "x",
                "x"
            )
        )
        repeat(times = 2) {
            repo.add(
                k = "b",
                v = listOf(element = "x")
            )
        }
        repo.add(
            k = "a",
            v = listOf(
                "z",
                "x",
                "z",
                "y"
            )
        )
        repo.set(
            k = "b",
            v = listOf(
                "y",
                "x",
                "y"
            )
        )
        additions.cancelAndJoin()
        replacements.cancelAndJoin()

        assertEquals(
            expected = 5L,
            actual = helper.pairRows()
        )
        assertEquals(
            expected = mapOf(
                "a" to listOf(
                    "x",
                    "z",
                    "y"
                ),
                "b" to listOf(
                    "y",
                    "x"
                )
            ),
            actual = repo.getAll()
        )
        assertEquals(
            expected = listOf(element = "b"),
            actual = cleared
        )
        assertEquals(
            expected = listOf(
                "a" to "x",
                "b" to "x",
                "a" to "z",
                "a" to "y",
                "b" to "y",
                "b" to "x"
            ),
            actual = inserted
        )
    }

    /** Both removal paths delete all legacy matches, emit one pair and drop an empty key. */
    @Test
    fun R42_removalsDeleteAllMatchesAndEmptyKeys() = databaseTest { helper ->
        val repo = helper.pairs()
        for (allKeys in listOf(
            false,
            true
        )) {
            helper.insertDuplicateRows()
            val removed = mutableListOf<Pair<String, String>>()
            val collector = record(
                flow = repo.onValueRemoved,
                events = removed
            )

            if (allKeys) {
                repo.removeWithValue(v = "x")
            } else {
                repo.remove(
                    k = "a",
                    v = listOf(
                        "x",
                        "x"
                    )
                )
            }
            collector.cancelAndJoin()
            assertEquals(
                expected = listOf(element = "a" to "x"),
                actual = removed
            )
            assertEquals(
                expected = 1L,
                actual = helper.pairRows()
            )
            assertEquals(
                expected = listOf(element = "y"),
                actual = repo.getAll(k = "a")
            )

            if (allKeys) {
                repo.removeWithValue(v = "y")
            } else {
                repo.remove(
                    k = "a",
                    v = listOf(element = "y")
                )
            }
            assertFalse(actual = repo.contains(k = "a"))
        }
    }

    /** An explicit empty replacement must remove the key from lookups and enumeration. */
    @Test
    fun R42_emptyReplacementDeletesKey() = databaseTest { helper ->
        val repo = helper.pairs()
        repo.add(
            k = "a",
            v = listOf(element = "x")
        )

        repo.set(
            k = "a",
            v = emptyList<String>()
        )

        assertFalse(actual = repo.contains(k = "a"))
        assertTrue(actual = repo.getAll().isEmpty())
    }

    /** A repeated ID returns and emits only the final document after the batch. */
    @Test
    fun R43_repeatedIdsReturnAndEmitFinalStateOnce() = databaseTest { helper ->
        val repo = helper.documents()
        val updates = mutableListOf<String>()
        val collector = record(
            flow = repo.updatedObjectsFlow,
            events = updates
        )

        val result = repo.update(
            "a" to "one",
            "a" to "two"
        )
        collector.cancelAndJoin()

        assertEquals(
            expected = listOf(element = "two"),
            actual = result
        )
        assertEquals(
            expected = result,
            actual = updates
        )
        assertEquals(
            expected = "two",
            actual = repo.getById(id = "a")
        )
    }

    /** Equal payloads belonging to distinct IDs remain separate update results. */
    @Test
    fun R43_equalFinalValuesRemainSeparateForDistinctIds() = databaseTest { helper ->
        val repo = helper.documents()
        helper.sqlOpenHelper.writableDatabase.execSQL("INSERT INTO docs VALUES (2, 'b', 'old')")

        val result = repo.update(
            "a" to "one",
            "b" to "two",
            "a" to "two"
        )

        assertEquals(
            expected = listOf(
                "two",
                "two"
            ),
            actual = result
        )
    }
}
