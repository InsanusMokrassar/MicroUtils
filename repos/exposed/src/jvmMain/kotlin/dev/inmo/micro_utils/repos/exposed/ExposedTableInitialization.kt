package dev.inmo.micro_utils.repos.exposed

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.SchemaUtils.addMissingColumnsStatements
import org.jetbrains.exposed.v1.jdbc.SchemaUtils.checkMappingConsistence
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction


/**
 * Initializes [tables] on [database]. Exposed prepares statements to create missing tables, add missing
 * columns and reconcile the remaining schema differences. Each phase commits independently, so a later
 * failure can leave earlier changes in place.
 *
 * @param inBatch Execute each phase's statements as a batch when true.
 * @param withLogs Log preparation and execution times and enable Exposed schema diagnostics.
 */
fun initTablesInTransaction(vararg tables: Table, database: Database, inBatch: Boolean = false, withLogs: Boolean = true) {
    transaction(database) {
        fun <R> logTimeSpent(message: String, withLogs: Boolean, block: () -> R): R {
            return if (withLogs) {
                val start = System.currentTimeMillis()
                val answer = block()
                exposedLogger.info(message + " took " + (System.currentTimeMillis() - start) + "ms")
                answer
            } else {
                block()
            }
        }
        fun Transaction.execStatements(inBatch: Boolean, statements: List<String>) {
            if (inBatch) {
                execInBatch(statements)
            } else {
                for (statement in statements) {
                    exec(statement)
                }
            }
        }
        with(TransactionManager.current()) {
            db.dialectMetadata.resetCaches()
            val createStatements = logTimeSpent("Preparing create tables statements", withLogs) {
                SchemaUtils.createStatements(*tables)
            }
            logTimeSpent("Executing create tables statements", withLogs) {
                execStatements(inBatch, createStatements)
                commit()
            }

            val alterStatements = logTimeSpent("Preparing alter table statements", withLogs) {
                addMissingColumnsStatements(tables = tables, withLogs)
            }
            logTimeSpent("Executing alter table statements", withLogs) {
                execStatements(inBatch, alterStatements)
                commit()
            }
            val executedStatements = createStatements + alterStatements
            logTimeSpent("Checking mapping consistence", withLogs) {
                val modifyTablesStatements = checkMappingConsistence(
                    tables = tables,
                    withLogs
                ).filter { it !in executedStatements }
                execStatements(inBatch, modifyTablesStatements)
                commit()
            }
            db.dialectMetadata.resetCaches()
        }
    }
}

/** Runs [initTablesInTransaction] for this table using the supplied batching and logging options. */
fun Table.initTable(database: Database, inBatch: Boolean, withLogs: Boolean) {
    initTablesInTransaction(this, database = database, inBatch = inBatch, withLogs = withLogs)
}
/** Initializes this table on [database] with logging enabled and statements executed individually. */
fun Table.initTable(database: Database) {
    initTable(database = database, inBatch = false, withLogs = true)
}

/** Initializes the repository table on [ExposedRepo.database] once its columns have been declared. */
fun <T> T.initTable() where T: ExposedRepo, T: Table = initTable(database)
