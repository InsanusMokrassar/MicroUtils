package dev.inmo.micro_utils.repos.exposed

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Table

/** Declares and returns a column on the receiving repository table before the schema is initialized. */
typealias ColumnAllocator<T> = Table.() -> Column<T>