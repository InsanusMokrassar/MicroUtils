package dev.inmo.micro_utils.repos.crud

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.createPaginationResult
import dev.inmo.micro_utils.repos.*

/**
 * Converts an ID to a SQLite selection argument. Strings pass through unchanged and other IDs use
 * `toString()`. A null ID throws [NullPointerException].
 */
val <T> T.asId: String
    get() = (this as? String) ?: this!!.toString()

/**
 * Queries a SQLite table through [helper] and decodes each cursor row with subclass-provided mappings.
 * The table must already exist and [idColumnName] must identify a single row using its [asId] encoding.
 * Page queries use SQLite's result order without an explicit `ORDER BY`. On this instance, ID
 * lookups share a lock with writes to that ID, and table scans wait for all writers. An existing
 * SQLite transaction controls its own isolation.
 *
 * @param helper Opens the database and provides the transactions used to read the table.
 */
abstract class AbstractAndroidCRUDRepo<ObjectType, IdType>(
    /** Subclasses can use this helper to run additional queries against the same database. */
    protected val helper: StandardSQLHelper
) : ReadCRUDRepo<ObjectType, IdType> {
    /** Shared by the read implementation and [AbstractMutableAndroidCRUDRepo] for the same table. */
    internal val repoLocker = AndroidRepoLocker(helper = helper.sqlOpenHelper)

    /** Name of the existing SQLite table containing the objects. */
    protected abstract val tableName: String
    /** Column matched against the string representation of a public object ID. */
    protected abstract val idColumnName: String
    /** Decodes the current row without moving or closing the cursor. */
    protected abstract suspend fun Cursor.toObject(): ObjectType
    /** Reads the public ID of the current row without moving the cursor, so [toObject] can read it too. */
    protected abstract suspend fun Cursor.toId(): IdType
    /** Obtains the full table size from an unbounded cursor for page metadata. */
    protected fun SQLiteDatabase.count(): Long = select(tableName).use {
        it.count
    }.toLong()

    /** Runs a blocking query using the encoded [id] and tests whether the cursor has any rows. */
    override suspend fun contains(id: IdType): Boolean = repoLocker.blockingRead(key = id.asId) {
        select(
            tableName,
            null,
            "$idColumnName=?",
            arrayOf(id.asId)
        ).use {
            it.count > 0
        }
    }

    /** Maps each cursor row to its ID and object during a single table scan. */
    override suspend fun getAll(): Map<IdType, ObjectType> = repoLocker.readTransaction {
        select(
            tableName,
            null,
            ""
        ).use {
            it.map {
                it.toId() to it.toObject()
            }
        }
    }.toMap()

    /** Limits the ID lookup to one row and returns its decoded object, or `null` for an empty cursor. */
    override suspend fun getById(id: IdType): ObjectType? = repoLocker.readTransaction(key = id.asId) {
        select(
            tableName,
            selection = "$idColumnName=?",
            selectionArgs = arrayOf(id.asId),
            limit = limitClause(1)
        ).use { c ->
            if (c.moveToFirst()) {
                c.toObject()
            } else {
                null
            }
        }
    }

    /** Applies a SQLite limit and offset, then counts all rows in the same transaction even for an empty page. */
    override suspend fun getByPagination(pagination: Pagination): PaginationResult<ObjectType> {
        return repoLocker.readTransaction {
            select(
                tableName,
                limit = pagination.limitClause()
            ).use {
                if (it.moveToFirst()) {
                    val resultList = mutableListOf(it.toObject())
                    while (it.moveToNext()) {
                        resultList.add(it.toObject())
                    }
                    resultList.createPaginationResult(pagination, count())
                } else {
                    emptyList<ObjectType>().createPaginationResult(pagination, count())
                }
            }
        }
    }

    /** Decodes only IDs for the requested slice and reports the full table size even for an empty page. */
    override suspend fun getIdsByPagination(pagination: Pagination): PaginationResult<IdType> {
        return repoLocker.readTransaction {
            select(
                tableName,
                limit = pagination.limitClause()
            ).use {
                if (it.moveToFirst()) {
                    val resultList = mutableListOf(it.toId())
                    while (it.moveToNext()) {
                        resultList.add(it.toId())
                    }
                    resultList.createPaginationResult(pagination, count())
                } else {
                    emptyList<IdType>().createPaginationResult(pagination, count())
                }
            }
        }
    }
}
