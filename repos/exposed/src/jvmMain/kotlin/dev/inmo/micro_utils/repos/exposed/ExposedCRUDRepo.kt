package dev.inmo.micro_utils.repos.exposed

/**
 * Defines the row mapping for CRUD operations. Implementations must associate each object with a unique,
 * stable ID so that [selectById] targets the same row for reads, updates and deletions.
 */
interface ExposedCRUDRepo<ObjectType, IdType> : CommonExposedRepo<IdType, ObjectType>
