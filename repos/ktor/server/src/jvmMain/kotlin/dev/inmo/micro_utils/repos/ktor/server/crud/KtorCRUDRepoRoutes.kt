package dev.inmo.micro_utils.repos.ktor.server.crud

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.CRUDRepo
import io.ktor.server.routing.Route
import kotlinx.serialization.*

/**
 * Exposes [originalRepo] under this route through [configureReadCRUDRepoRoutes] and
 * [configureWriteCRUDRepoRoutes]. [idDeserializer] handles the ID query parameter for reads.
 * Ktor handles the request bodies for batch writes and the WebSocket event payloads separately.
 */
inline fun <reified ObjectType : Any, reified IdType : Any, reified InputValue : Any> Route.configureCRUDRepoRoutes(
    originalRepo: CRUDRepo<ObjectType, IdType, InputValue>,
    noinline idDeserializer: suspend (String) -> IdType
) {
    configureReadCRUDRepoRoutes(originalRepo, idDeserializer)
    configureWriteCRUDRepoRoutes(originalRepo)
}

/**
 * Installs the CRUD queries, mutations and change streams. Decodes text ID query values
 * with [idsSerializer] and [serialFormat] after Ktor has decoded the URL.
 */
inline fun <reified ObjectType : Any, reified IdType : Any, reified InputValue : Any> Route.configureCRUDRepoRoutes(
    originalRepo: CRUDRepo<ObjectType, IdType, InputValue>,
    idsSerializer: KSerializer<IdType>,
    serialFormat: StringFormat
) = configureCRUDRepoRoutes(originalRepo) {
    serialFormat.decodeFromString(idsSerializer, it)
}

/**
 * Installs the CRUD queries, mutations and change streams. Decodes hexadecimal ID query
 * values using the binary [serialFormat] and [idsSerializer].
 */
inline fun <reified ObjectType : Any, reified IdType : Any, reified InputValue : Any> Route.configureCRUDRepoRoutes(
    originalRepo: CRUDRepo<ObjectType, IdType, InputValue>,
    idsSerializer: KSerializer<IdType>,
    serialFormat: BinaryFormat
) = configureCRUDRepoRoutes(originalRepo) {
    serialFormat.decodeHex(idsSerializer, it)
}
