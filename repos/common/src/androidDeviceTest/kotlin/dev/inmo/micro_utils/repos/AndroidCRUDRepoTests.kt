package dev.inmo.micro_utils.repos

import android.database.Cursor
import androidx.core.content.contentValuesOf
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests
import dev.inmo.micro_utils.repos.crud.AbstractMutableAndroidCRUDRepo
import org.junit.Rule
import java.util.UUID

/** Runs the CRUD contracts with public string identifiers separate from SQLite row IDs. */
class AndroidCRUDRepoTests : CommonCRUDRepoTests() {
    /** Empty database owned by this test case. */
    @get:Rule
    val database = AndroidDatabaseRule()

    /** Bound the number of SQLite transactions in the repeated write and delete checks. */
    override val testSequencesSize = 5

    /** Create the document schema and use the Android implementation for all reads and writes. */
    override val repoCreator: suspend () -> CRUDRepo<Registered, String, New> = {
        database.helper.sqlOpenHelper.writableDatabase.execSQL(
            "CREATE TABLE docs(_id INTEGER PRIMARY KEY, docid TEXT UNIQUE NOT NULL, data TEXT NOT NULL)"
        )
        object : AbstractMutableAndroidCRUDRepo<Registered, String, New>(helper = database.helper) {
            /** Table containing one row per stored object. */
            override val tableName = "docs"

            /** Public ID column used by lookups, updates and deletions. */
            override val idColumnName = "docid"

            /** Decode the public ID from the current row. */
            override suspend fun Cursor.toId() = getString(columnName = idColumnName)

            /** Read the assigned ID alongside the payload for this row. */
            override suspend fun Cursor.toObject() = Registered(
                id = toId(),
                data = getString(columnName = "data")
            )

            /** Assign a new ID only on insert and keep it through each replacement. */
            override suspend fun New.asContentValues(id: String?) = contentValuesOf(
                idColumnName to (id ?: UUID.randomUUID().toString()),
                "data" to data
            )
        }
    }
}
