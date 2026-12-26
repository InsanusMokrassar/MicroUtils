package dev.inmo.micro_utils.repos

import android.database.sqlite.SQLiteOpenHelper
import dev.inmo.micro_utils.repos.common.tests.VersionsRepoTests
import dev.inmo.micro_utils.repos.versions.StandardVersionsRepoProxy
import dev.inmo.micro_utils.repos.versions.sharedPreferencesVersionsProxy
import org.junit.Rule

/** Verify migration recovery with database-specific versions stored in SharedPreferences. */
class AndroidPreferencesVersionsRepoTests : VersionsRepoTests<SQLiteOpenHelper>() {
    /** Named helper that receives the migration callbacks. */
    @get:Rule
    val database = AndroidDatabaseRule()

    /** Dedicated preference file for all table names in this test case. */
    @get:Rule
    val preferences = AndroidPreferencesRule()

    /** Bind the version entries to this database while keeping storage private to the case. */
    override val repoCreator: suspend () -> StandardVersionsRepoProxy<SQLiteOpenHelper> = {
        preferences.context.sharedPreferencesVersionsProxy(
            database = database.helper.sqlOpenHelper,
            preferencesName = preferences.name
        )
    }
}
