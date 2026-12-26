package dev.inmo.micro_utils.repos.ktor.server.crud

import dev.inmo.micro_utils.ktor.common.decodeHex
import dev.inmo.micro_utils.ktor.server.*
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.extractPagination
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import dev.inmo.micro_utils.repos.ktor.common.countRouting
import dev.inmo.micro_utils.repos.ktor.common.crud.*
import dev.inmo.micro_utils.repos.ktor.common.getAllRoute
import dev.inmo.micro_utils.repos.ktor.common.idParameterName
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.util.reflect.typeInfo
import kotlinx.serialization.*

/**
 * Registers GET handlers for object and ID pages, lookup, membership, the full ID mapping
 * and count. Page requests use the `ppage` and `psize` query parameters.
 * Response types are resolved at registration so Ktor retains the object and ID types even for empty results.
 *
 * Lookup and membership require an `id` parameter and return HTTP 400 when it is absent.
 * [idDeserializer] receives the URL-decoded parameter. A null lookup result from [originalRepo]
 * becomes HTTP 204 No Content.
 */
inline fun <reified ObjectType, reified IdType> Route.configureReadCRUDRepoRoutes(
    originalRepo: ReadCRUDRepo<ObjectType, IdType>,
    noinline idDeserializer: suspend (String) -> IdType
) {
    val paginationWithObjectsTypeInfo = typeInfo<PaginationResult<ObjectType>>()
    val paginationWithIdsTypeInfo = typeInfo<PaginationResult<IdType>>()
    val objectTypeInfo = typeInfo<ObjectType>()
    val containsTypeInfo = typeInfo<Boolean>()
    val mapTypeInfo = typeInfo<Map<IdType, ObjectType>>()
    val countTypeInfo = typeInfo<Long>()

    get(getByPaginationRouting) {
        val pagination = call.request.queryParameters.extractPagination

        call.respond(
            message = originalRepo.getByPagination(pagination = pagination),
            typeInfo = paginationWithObjectsTypeInfo
        )
    }

    get(getIdsByPaginationRouting) {
        val pagination = call.request.queryParameters.extractPagination

        call.respond(
            message = originalRepo.getIdsByPagination(pagination = pagination),
            typeInfo = paginationWithIdsTypeInfo
        )
    }

    get(getByIdRouting) {
        val id = idDeserializer(
            call.getQueryParameterOrSendError(idParameterName) ?: return@get
        )

        val result = originalRepo.getById(id)

        if (result == null) {
            call.respond(HttpStatusCode.NoContent)
        } else {
            call.respond(
                message = result,
                typeInfo = objectTypeInfo
            )
        }
    }

    get(containsRouting) {
        val id = idDeserializer(
            call.getQueryParameterOrSendError(idParameterName) ?: return@get
        )

        call.respond(
            message = originalRepo.contains(id = id),
            typeInfo = containsTypeInfo
        )
    }

    get(getAllRoute) {
        call.respond(
            message = originalRepo.getAll(),
            typeInfo = mapTypeInfo
        )
    }

    get(countRouting) {
        call.respond(
            message = originalRepo.count(),
            typeInfo = countTypeInfo
        )
    }
}

/** Installs the read routes using [serialFormat] and [idsSerializer] to decode text IDs for lookup and membership. */
inline fun <reified ObjectType, reified IdType> Route.configureReadCRUDRepoRoutes(
    originalRepo: ReadCRUDRepo<ObjectType, IdType>,
    idsSerializer: KSerializer<IdType>,
    serialFormat: StringFormat
) = configureReadCRUDRepoRoutes(originalRepo) {
    serialFormat.decodeFromString(idsSerializer, it)
}

/** Installs the read routes for IDs sent as hexadecimal strings of the bytes encoded by [serialFormat]. */
inline fun <reified ObjectType, reified IdType> Route.configureReadCRUDRepoRoutes(
    originalRepo: ReadCRUDRepo<ObjectType, IdType>,
    idsSerializer: KSerializer<IdType>,
    serialFormat: BinaryFormat
) = configureReadCRUDRepoRoutes(originalRepo) {
    serialFormat.decodeHex(idsSerializer, it)
}
