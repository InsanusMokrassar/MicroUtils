package dev.inmo.micro_utils.repos

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.ExternalResource
import java.util.UUID

/** Owns a fresh named SQLite database for one inherited repository test. */
class AndroidDatabaseRule : ExternalResource() {
    /** Application that owns the database file. */
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** Unique name also used by the preference-backed version proxy to scope table names. */
    private val name = "repo-${UUID.randomUUID()}.db"

    /** Shared helper for the operations and migration callbacks in this test. */
    val helper = StandardSQLHelper(
        context = context,
        name = name
    )

    /** Release the database before deleting its files, even when a contract assertion fails. */
    override fun after() {
        helper.sqlOpenHelper.close()
        context.deleteDatabase(name)
    }
}
