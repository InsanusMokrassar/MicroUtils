package dev.inmo.micro_utils.repos

import android.database.sqlite.SQLiteOpenHelper
import dev.inmo.micro_utils.repos.common.tests.VersionsRepoTests
import dev.inmo.micro_utils.repos.versions.AndroidSQLStandardVersionsRepoProxy
import dev.inmo.micro_utils.repos.versions.StandardVersionsRepoProxy
import org.junit.Rule

/** Verify version storage and migration recovery using the SQLite metadata table. */
class AndroidSQLVersionsRepoTests : VersionsRepoTests<SQLiteOpenHelper>() {
    /** Database for both the version table and the migration callbacks. */
    @get:Rule
    val database = AndroidDatabaseRule()

    /** Install a fresh version table on first use. */
    override val repoCreator: suspend () -> StandardVersionsRepoProxy<SQLiteOpenHelper> = {
        AndroidSQLStandardVersionsRepoProxy(database = database.helper.sqlOpenHelper)
    }
}
