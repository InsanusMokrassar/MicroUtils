@file:Suppress("NOTHING_TO_INLINE")

package dev.inmo.micro_utils.repos.versions

import android.content.Context
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.content.edit
import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.lockerStripe
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.keyvalue.keyValueStore

/**
 * Scopes table versions in [preferencesName] to a named SQLite [database].
 * Other stores and unnamed helpers keep using the original table-name keys.
 *
 * A legacy version belongs to the first database that already contains the table.
 * Opening an empty database first must leave the legacy entry available to its owner.
 * Each named database proxy coordinates lookups and changes per table. A lookup can move
 * a legacy entry and therefore requires the same exclusive access as an explicit update.
 */
@PublishedApi
internal fun <T> Context.sharedPreferencesVersionsProxy(
    database: T,
    preferencesName: String
): StandardVersionsRepoProxy<T> {
    val helper = database as? SQLiteOpenHelper
    val name = helper?.databaseName ?: return KeyValueBasedVersionsRepoProxy(
        keyValueStore = keyValueStore(name = preferencesName),
        database = database
    )
    val preferences = getSharedPreferences(
        preferencesName,
        Context.MODE_PRIVATE
    )
    // The length disambiguates names that contain the separator.
    val prefix = "${name.length}:$name:"

    return object : StandardVersionsRepoProxy<T> {
        /** Protects the legacy lookup, ownership check and move from a concurrent table update. */
        private val versions = SmartKeyRWLocker<Int>()

        /** Original storage object on which [StandardVersionsRepo] runs migration callbacks. */
        override val database: T = database

        /**
         * Reads the database-specific entry first. If only a legacy entry exists, moves it to the
         * current database's key when SQLite confirms that the table exists.
         *
         * @return The stored or migrated version, or `null` if neither belongs to this database.
         */
        override suspend fun getTableVersion(tableName: String): Int? = versions.withWriteLock(
            key = tableName.lockerStripe(),
        ) {
            val key = "$prefix$tableName"
            val entries = preferences.all
            val current = entries[key] as? Int
            if (current != null) {
                return@withWriteLock current
            }

            val legacy = entries[tableName] as? Int ?: return@withWriteLock null
            val exists = helper.readableDatabase.select(
                table = "sqlite_master",
                columns = arrayOf("name"),
                selection = "type = 'table' AND name = ? COLLATE NOCASE",
                selectionArgs = arrayOf(tableName)
            ).use { cursor ->
                cursor.moveToFirst()
            }
            if (!exists) {
                return@withWriteLock null
            }

            preferences.edit {
                putInt(
                    key,
                    legacy
                )
                remove(tableName)
            }
            legacy
        }

        /** Writes [version] under the database-specific key for [tableName] in a single edit. */
        override suspend fun updateTableVersion(
            tableName: String,
            version: Int
        ) = versions.withWriteLock(key = tableName.lockerStripe()) {
            preferences.edit {
                putInt(
                    "$prefix$tableName",
                    version
                )
            }
        }
    }
}

/**
 * Runs migrations on [database] and stores versions in the private `SPVersionsRepo` preferences.
 * Named SQLite helpers use database-specific keys and can claim legacy entries for existing tables.
 * Other storage objects use the table name as the preference key.
 */
inline fun <T> Context.versionsKeyValueRepo(
    database: T
): VersionsRepo<T> = StandardVersionsRepo(
    sharedPreferencesVersionsProxy(
        database = database,
        preferencesName = "SPVersionsRepo"
    )
)
/**
 * Uses [versionsKeyValueRepo] for a SQLite helper. A named [database] scopes version entries by
 * both database and table name. An unnamed helper shares table-name keys with other unnamed stores.
 */
inline fun Context.versionsKeyValueRepoForSQL(
    database: SQLiteOpenHelper
) = versionsKeyValueRepo(database)

/**
 * Creates the SQLite migration repository backed by [context]'s `SPVersionsRepo` preferences.
 * The helper [database] supplies the database name and receives the migration callbacks.
 */
inline fun versionsRepo(
    context: Context,
    database: SQLiteOpenHelper
) = context.versionsKeyValueRepoForSQL(database)
