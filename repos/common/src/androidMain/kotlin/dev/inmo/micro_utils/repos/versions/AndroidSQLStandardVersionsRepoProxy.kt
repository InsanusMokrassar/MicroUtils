package dev.inmo.micro_utils.repos.versions

import android.database.sqlite.SQLiteOpenHelper
import androidx.core.content.contentValuesOf
import dev.inmo.micro_utils.repos.*

/**
 * Creates a [StandardVersionsRepo] that runs migrations on [database] and stores completed version
 * steps in the same SQLite database.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun versionsRepo(database: SQLiteOpenHelper): VersionsRepo<SQLiteOpenHelper> = StandardVersionsRepo(
    AndroidSQLStandardVersionsRepoProxy(database)
)

/**
 * Creates the `AndroidSQLStandardVersionsRepo` table if needed in a blocking transaction during
 * construction. Subsequent lookups and writes use the helper's suspending writable transactions
 * under per-table locks on this proxy.
 *
 * @param database Helper for both the version table and the tables being migrated.
 */
class AndroidSQLStandardVersionsRepoProxy(
    /** Opens the SQLite database containing both the version table and the tables being migrated. */
    override val database: SQLiteOpenHelper
) : StandardVersionsRepoProxy<SQLiteOpenHelper> {
    /** Coordinates version lookups and updates for the same table name. */
    private val repoLocker = AndroidRepoLocker(helper = database)

    /** Metadata table shared by all tracked tables in this database. */
    private val tableName: String = "AndroidSQLStandardVersionsRepo"
    /** Column used to look up the migrated table by name. */
    private val tableNameColumnName = "tableName"
    /** Column holding the most recently recorded migration step. */
    private val tableVersionColumnName = "version"

    init {
        database.blockingWritableTransaction {
            createTable(
                tableName,
                tableNameColumnName to ColumnType.Text.NOT_NULLABLE,
                tableVersionColumnName to ColumnType.Numeric.INTEGER()
            )
        }
    }

    /** Reads the first matching version or returns `null` when [tableName] has no record. */
    override suspend fun getTableVersion(tableName: String): Int? = repoLocker.read(key = tableName) {
        database.writableTransaction {
            select(
                this@AndroidSQLStandardVersionsRepoProxy.tableName,
                selection = "$tableNameColumnName=?",
                selectionArgs = arrayOf(tableName),
                limit = limitClause(1)
            ).use {
                if (it.moveToFirst()) {
                    it.getInt(tableVersionColumnName)
                } else {
                    null
                }
            }
        }
    }

    /**
     * Updates matching rows and attempts to insert a record if none were updated. The insert result
     * is unchecked, so a failure reported only by SQLite's `-1` return value goes unnoticed.
     */
    override suspend fun updateTableVersion(tableName: String, version: Int) {
        repoLocker.write(key = tableName) {
            database.writableTransaction {
                val updated = update(
                    this@AndroidSQLStandardVersionsRepoProxy.tableName,
                    contentValuesOf(tableVersionColumnName to version),
                    "$tableNameColumnName=?",
                    arrayOf(tableName)
                ) > 0
                if (!updated) {
                    insert(this@AndroidSQLStandardVersionsRepoProxy.tableName, null, contentValuesOf(tableNameColumnName to tableName, tableVersionColumnName to version))
                }
            }
        }
    }
}
