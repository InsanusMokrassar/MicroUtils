package dev.inmo.micro_utils.repos

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.inmo.micro_utils.coroutines.safely
import dev.inmo.micro_utils.repos.versions.*
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Opens a SQLite database for Android repositories and supplies a lazy [versionsRepo] for per-table
 * migrations. The helper's own creation and upgrade callbacks are empty. Callers run table migrations
 * explicitly through [versionsRepo].
 *
 * @param context Context for opening the database and optional version preferences.
 * @param name SQLite database name, also used to scope table versions in preferences.
 * @param factory Optional cursor factory passed to [SQLiteOpenHelper].
 * @param version SQLite database version, separate from the per-table versions.
 * @param errorHandler Optional handler for database corruption.
 * @param useSharedPreferencesForVersions Store versions in `AndroidSPStandardVersionsRepo` preferences
 * when true. The default stores them in a table in the same SQLite database.
 */
class StandardSQLHelper(
    context: Context,
    name: String,
    factory: SQLiteDatabase.CursorFactory? = null,
    version: Int = 1,
    errorHandler: DatabaseErrorHandler? = null,
    useSharedPreferencesForVersions: Boolean = false
) {
    /** Shared database helper used for transactions and passed to table migration callbacks. */
    val sqlOpenHelper = object : SQLiteOpenHelper(context, name, factory, version, errorHandler) {
        /** Leaves table creation to the repositories and their migration callbacks. */
        override fun onCreate(db: SQLiteDatabase?) {}

        /** Leaves schema changes to per-table version updates. */
        override fun onUpgrade(db: SQLiteDatabase?, oldVersion: Int, newVersion: Int) {}
    }
    /** Creates the selected SQLite or preference-backed version store on first access. */
    val versionsRepo: VersionsRepo<SQLiteOpenHelper> by lazy {
        StandardVersionsRepo(
            if (useSharedPreferencesForVersions) {
                context.sharedPreferencesVersionsProxy(
                    database = sqlOpenHelper,
                    preferencesName = "AndroidSPStandardVersionsRepo"
                )
            } else {
                AndroidSQLStandardVersionsRepoProxy(sqlOpenHelper)
            }
        )
    }

    /** Runs [block] on the writable database using the coroutine transaction context. */
    suspend fun <T> writableTransaction(block: suspend SQLiteDatabase.() -> T): T = sqlOpenHelper.writableTransaction(block)

    /** Runs [block] on the readable database using the coroutine transaction context. */
    suspend fun <T> readableTransaction(block: suspend SQLiteDatabase.() -> T): T = sqlOpenHelper.readableTransaction(block)
}

/** Runs [block] on the calling thread, joining an active transaction on the writable database if present. */
fun <T> SQLiteOpenHelper.blockingWritableTransaction(block: SQLiteDatabase.() -> T): T {
    return writableDatabase.blockingTransaction(block)
}
/** Runs [block] on the calling thread, joining an active transaction on the readable database if present. */
fun <T> SQLiteOpenHelper.blockingReadableTransaction(block: SQLiteDatabase.() -> T): T {
    return readableDatabase.blockingTransaction(block)
}

/** Uses [StandardSQLHelper.sqlOpenHelper] to run a writable transaction on the calling thread. */
fun <T> StandardSQLHelper.blockingWritableTransaction(block: SQLiteDatabase.() -> T): T {
    return sqlOpenHelper.blockingWritableTransaction(block)
}
/** Uses [StandardSQLHelper.sqlOpenHelper] to run a readable transaction on the calling thread. */
fun <T> StandardSQLHelper.blockingReadableTransaction(block: SQLiteDatabase.() -> T): T {
    return sqlOpenHelper.blockingReadableTransaction(block)
}

/** Runs [block] on the writable database, reusing the current [TransactionContext] when nested. */
suspend fun <T> SQLiteOpenHelper.writableTransaction(block: suspend SQLiteDatabase.() -> T): T {
    return writableDatabase.transaction(block)
}

/** Runs [block] on the readable database, reusing the current [TransactionContext] when nested. */
suspend fun <T> SQLiteOpenHelper.readableTransaction(block: suspend SQLiteDatabase.() -> T): T {
    return readableDatabase.transaction(block)
}
