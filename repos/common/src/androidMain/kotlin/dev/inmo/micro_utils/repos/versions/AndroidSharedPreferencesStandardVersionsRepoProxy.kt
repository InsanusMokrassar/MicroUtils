@file:Suppress("NOTHING_TO_INLINE")

package dev.inmo.micro_utils.repos.versions

import android.content.Context
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.content.edit
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.keyvalue.keyValueStore

/**
 * Scopes table versions in [preferencesName] to a named SQLite [database].
 * Other stores and unnamed helpers keep using the original table-name keys.
 *
 * A legacy version belongs to the first database that already contains the table.
 * Opening an empty database first must leave the legacy entry available to its owner.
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
        override val database: T = database

        override suspend fun getTableVersion(tableName: String): Int? {
            val key = "$prefix$tableName"
            val versions = preferences.all
            val current = versions[key] as? Int
            if (current != null) {
                return current
            }

            val legacy = versions[tableName] as? Int ?: return null
            val exists = helper.readableDatabase.select(
                table = "sqlite_master",
                columns = arrayOf("name"),
                selection = "type = 'table' AND name = ? COLLATE NOCASE",
                selectionArgs = arrayOf(tableName)
            ).use { cursor ->
                cursor.moveToFirst()
            }
            if (!exists) {
                return null
            }

            preferences.edit {
                putInt(
                    key,
                    legacy
                )
                remove(tableName)
            }
            return legacy
        }

        override suspend fun updateTableVersion(
            tableName: String,
            version: Int
        ) {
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
 * Will create [VersionsRepo] based on [T], but versions will be stored in [KeyValueRepo]
 *
 * @receiver Will be used to create [KeyValueBasedVersionsRepoProxy] via [keyValueStore] and pass it to [StandardVersionsRepo]
 *
 * @see [KeyValueBasedVersionsRepoProxy]
 * @see [keyValueStore]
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
 * Will create [VersionsRepo] based on [SQLiteOpenHelper], but versions will be stored in [KeyValueRepo]
 *
 * @receiver Will be used to create [KeyValueRepo] via [keyValueStore] and pass it to [StandardVersionsRepo]
 *
 * @see [keyValueStore]
 */
inline fun Context.versionsKeyValueRepoForSQL(
    database: SQLiteOpenHelper
) = versionsKeyValueRepo(database)

/**
 * Will create [VersionsRepo] based on [SQLiteOpenHelper], but versions will be stored in [KeyValueRepo]
 *
 * @param context Will be used to create [KeyValueRepo] via [keyValueStore] and pass it to [StandardVersionsRepo]
 *
 * @see [keyValueStore]
 */
inline fun versionsRepo(
    context: Context,
    database: SQLiteOpenHelper
) = context.versionsKeyValueRepoForSQL(database)
