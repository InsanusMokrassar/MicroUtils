package dev.inmo.micro_utils.repos.exposed

import dev.inmo.micro_utils.repos.Repo
import org.jetbrains.exposed.v1.core.FieldSet
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.selectAll

/**
 * A repository whose rows can be queried as an Exposed `FieldSet`.
 * Implementations must expose a [database] that contains the fields and supply a fresh [selectAll] query
 * for each invocation. Callers can add filters, ordering and page limits to that query.
 */
interface ExposedRepo : Repo, FieldSet {
    /** Database in which implementations must execute queries against this field set. */
    val database: Database
    /**
     * Builds a query for the repository's full result set in the current transaction.
     * The default implementation selects all fields. Overrides must include the columns needed to decode each row.
     */
    val selectAll: Transaction.() -> Query
        get() = { (this@ExposedRepo as FieldSet).selectAll() }
}
