package dev.inmo.micro_utils.repos.exposed.versions

import dev.inmo.micro_utils.repos.exposed.ExposedRepo
import dev.inmo.micro_utils.repos.exposed.initTable
import dev.inmo.micro_utils.repos.versions.*
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

/**
 * Creates a [StandardVersionsRepo] that runs migration callbacks on [database] and records completed
 * steps in that database's `ExposedVersionsProxy` table.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun versionsRepo(database: Database): VersionsRepo<Database> = StandardVersionsRepo(
    ExposedStandardVersionsRepoProxy(database)
)

/**
 * Initializes the version table during construction. Each lookup or write uses a JDBC transaction
 * on [database]. [StandardVersionsRepo] calls the write after each migration step succeeds.
 *
 * @param database Database holding both the tracked tables and their version records.
 */
class ExposedStandardVersionsRepoProxy(
    /** Migration target that also holds the version table. */
    override val database: Database
) : StandardVersionsRepoProxy<Database>, Table("ExposedVersionsProxy"), ExposedRepo {
    /** Name used to locate a table's version record. */
    val tableNameColumn = text("tableName")
    /** Last recorded migration step for the named table. */
    val tableVersionColumn = integer("tableVersion")

    init {
        initTable()
    }

    /** Selects the first version for [tableName], returning `null` when the table has no recorded version. */
    override suspend fun getTableVersion(tableName: String): Int? = transaction(database) {
        selectAll().where { tableNameColumn.eq(tableName) }.limit(1).firstOrNull() ?.getOrNull(tableVersionColumn)
    }

    /** Updates rows matching [tableName] and inserts a new record if no rows were updated. */
    override suspend fun updateTableVersion(tableName: String, version: Int) {
        transaction(database) {
            val updated = update(
                { tableNameColumn.eq(tableName) }
            ) {
                it[tableVersionColumn] = version
            } > 0
            if (!updated) {
                insert {
                    it[tableNameColumn] = tableName
                    it[tableVersionColumn] = version
                }
            }
        }
    }

}
