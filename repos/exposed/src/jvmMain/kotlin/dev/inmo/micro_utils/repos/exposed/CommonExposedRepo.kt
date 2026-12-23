package dev.inmo.micro_utils.repos.exposed

import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.or

/**
 * Defines how repository rows map to identifiers and objects. The predicate for an ID must match exactly
 * the rows whose [asId] produces that ID. Several rows may share an ID in a one-to-many repository.
 */
interface CommonExposedRepo<IdType, ObjectType> : ExposedRepo {
    /** Decodes the stored object or value from a row returned by [selectAll]. */
    val ResultRow.asObject: ObjectType
    /** Decodes the identifier that [selectById] must accept to find this row. */
    val ResultRow.asId: IdType
    /** Builds a predicate matching every row for the supplied identifier. */
    val selectById: (IdType) -> Op<Boolean>
    /**
     * Matches rows for any supplied identifier and no rows for an empty list.
     * The default combines individual [selectById] predicates with SQL `OR`.
     */
    val selectByIds: (List<IdType>) -> Op<Boolean>
        get() = {
            if (it.isEmpty()) {
                Op.FALSE
            } else {
                var op = it.firstOrNull() ?.let { selectById(it) } ?: Op.FALSE
                var i = 1
                while (i < it.size) {
                    op = op.or(selectById(it[i]))
                    i++
                }
                op
            }
        }
}
