package dev.inmo.micro_utils.repos

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.lockerStripe
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import kotlin.coroutines.coroutineContext

/**
 * Coordinates operations on one repository instance by the key as stored in SQLite.
 * A missing key covers the whole table, including scans and writes to multiple rows.
 *
 * @param helper Opens the database used to detect transactions owned by the caller.
 */
internal class AndroidRepoLocker(private val helper: SQLiteOpenHelper) {
    /** Different encoded keys can share one of the bounded number of lock slots. */
    private val locker = SmartKeyRWLocker<Int>()

    /**
     * An outer transaction already controls SQLite isolation. Waiting for another caller's lock
     * while holding that transaction could block the caller trying to enter SQLite.
     */
    private suspend fun inTransaction(): Boolean =
        coroutineContext[TransactionContext] != null || helper.readableDatabase.inTransaction()

    /** Keeps the whole [action] under the same read lock, including a count followed by a page. */
    suspend fun <R> read(
        key: String? = null,
        action: suspend () -> R,
    ): R = when {
        inTransaction() -> action()
        key == null -> locker.withReadAcquire {
            action()
        }
        else -> locker.withReadAcquire(key = key.lockerStripe()) {
            action()
        }
    }

    /** Covers all writes and subsequent reloads in [action], leaving flow publication to the caller. */
    suspend fun <R> write(
        key: String? = null,
        action: suspend () -> R,
    ): R = when {
        inTransaction() -> action()
        key == null -> locker.withWriteLock {
            action()
        }
        else -> locker.withWriteLock(key = key.lockerStripe()) {
            action()
        }
    }

    /** Enters a suspending read transaction after acquiring the appropriate read lock. */
    suspend fun <R> readTransaction(
        key: String? = null,
        query: suspend SQLiteDatabase.() -> R,
    ): R = read(key = key) {
        helper.readableTransaction(block = query)
    }

    /** Runs one blocking query under the lock selected by [key]. */
    suspend fun <R> blockingRead(
        key: String? = null,
        query: SQLiteDatabase.() -> R,
    ): R = read(key = key) {
        helper.blockingReadableTransaction(block = query)
    }

    /** Runs one blocking change under the lock selected by [key]. */
    suspend fun <R> blockingWrite(
        key: String? = null,
        change: SQLiteDatabase.() -> R,
    ): R = write(key = key) {
        helper.blockingWritableTransaction(block = change)
    }
}
