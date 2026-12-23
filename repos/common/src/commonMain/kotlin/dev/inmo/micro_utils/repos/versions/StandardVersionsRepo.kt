package dev.inmo.micro_utils.repos.versions

import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.Repo

/**
 * Stores the last completed migration step for each table managed by [StandardVersionsRepo].
 * Keep the version records associated with [database]. A subsequent read must see a
 * successful update to the same table without affecting any other table.
 *
 * @param T Receiver used by the creation and migration callbacks.
 */
interface StandardVersionsRepoProxy<T> : Repo {
    /** Storage passed to migration callbacks. Version metadata may live in a separate store. */
    val database: T

    /**
     * Returns the recorded version for [tableName], or `null` if no version is recorded.
     * A stored zero is distinct from a missing record.
     */
    suspend fun getTableVersion(tableName: String): Int?

    /**
     * Inserts or replaces the version for [tableName] with [version]. The caller has
     * already run the migration for that step.
     */
    suspend fun updateTableVersion(tableName: String, version: Int)
}

/**
 * Runs creation and migration callbacks on [StandardVersionsRepoProxy.database] and saves
 * progress through [proxy] after each successful step. Calls through this instance serialize
 * the whole migration for each table. Separate instances still need external coordination.
 * Callbacks run under the lock and must not start a nested migration through this instance.
 * A lock does not roll back database changes on failure.
 *
 * @param proxy Provides the migration target and its per-table version records.
 */
class StandardVersionsRepo<T>(
    private val proxy: StandardVersionsRepoProxy<T>
) : VersionsRepo<T> {
    /** Covers the initial read, callbacks and progress writes for one table. */
    private val migrations = SmartKeyRWLocker<String>()

    /**
     * Reads the version once under the table lock. A missing record triggers [onCreate] followed by the step
     * from zero to one, even for a target below one. Each subsequent step calls [onUpdate]
     * before saving its version. A failure stops the loop and propagates to the caller.
     */
    override suspend fun setTableVersion(
        tableName: String,
        version: Int,
        onCreate: suspend T.() -> Unit,
        onUpdate: suspend T.(from: Int, to: Int) -> Unit
    ) = migrations.withWriteLock(key = tableName) {
        var currentVersion = proxy.getTableVersion(tableName = tableName)
        if (currentVersion == null) {
            proxy.database.onCreate()
        }
        while (currentVersion == null || currentVersion < version) {
            val oldVersion = currentVersion ?: 0
            currentVersion = oldVersion + 1
            proxy.database.onUpdate(oldVersion, currentVersion)

            proxy.updateTableVersion(
                tableName = tableName,
                version = currentVersion
            )
        }
    }
}
