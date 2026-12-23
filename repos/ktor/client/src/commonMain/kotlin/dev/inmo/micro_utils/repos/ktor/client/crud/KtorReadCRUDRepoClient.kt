package dev.inmo.micro_utils.repos.ktor.client.crud

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import dev.inmo.micro_utils.repos.ktor.client.containsTypeInfo
import dev.inmo.micro_utils.repos.ktor.client.countTypeInfo
import dev.inmo.micro_utils.repos.ktor.common.countRouting
import dev.inmo.micro_utils.repos.ktor.common.crud.*
import dev.inmo.micro_utils.repos.ktor.common.getAllRoute
import dev.inmo.micro_utils.repos.ktor.common.idParameterName
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.get
import io.ktor.http.*
import io.ktor.util.reflect.TypeInfo
import io.ktor.util.reflect.typeInfo
import kotlinx.serialization.*

/**
 * Sends a GET request for each read. The server selects page contents and order.
 * Single-object lookups enable status validation. Other requests use the client's validation settings.
 *
 * @param baseUrl Root of the CRUD routes, without a trailing slash.
 * @param httpClient Client configured to decode the server's response bodies.
 * @param objectType Response type for one stored object.
 * @param paginationObjectType Response type for a page of objects.
 * @param paginationIdType Response type for a page of IDs.
 * @param contentType Content type set on each request.
 * @param mapTypeInfo Response type for the complete ID-to-object map.
 * @param idSerializer Encodes an ID as a URL-safe query value for [getById] and [contains].
 */
class KtorReadCRUDRepoClient<ObjectType, IdType> (
    private val baseUrl: String,
    private val httpClient: HttpClient,
    private val objectType: TypeInfo,
    private val paginationObjectType: TypeInfo,
    private val paginationIdType: TypeInfo,
    private val contentType: ContentType,
    private val mapTypeInfo: TypeInfo,
    private val idSerializer: suspend (IdType) -> String
) : ReadCRUDRepo<ObjectType, IdType> {
    /** Sends the page number and size and decodes the server's page of objects, including the total. */
    override suspend fun getByPagination(pagination: Pagination): PaginationResult<ObjectType> = httpClient.get(
        buildStandardUrl(baseUrl, getByPaginationRouting, pagination.asUrlQueryParts)
    ) {
        contentType(contentType)
    }.body(paginationObjectType)
    /** Requests the ID page directly, preserving the concrete ID type during deserialization. */
    override suspend fun getIdsByPagination(pagination: Pagination): PaginationResult<IdType> = httpClient.get(
        buildStandardUrl(baseUrl, getIdsByPaginationRouting, pagination.asUrlQueryParts)
    ) {
        contentType(contentType)
    }.body(paginationIdType)

    /**
     * Requests the object for the serialized [id]. HTTP failures propagate through Ktor's status validation.
     *
     * @return The decoded object, or `null` for HTTP 204 No Content.
     */
    override suspend fun getById(id: IdType): ObjectType? = httpClient.get(
        buildStandardUrl(
            baseUrl,
            getByIdRouting,
            mapOf(
                idParameterName to idSerializer(id)
            )
        )
    ) {
        expectSuccess = true
        contentType(contentType)
    }.takeIf { it.status != HttpStatusCode.NoContent } ?.body<ObjectType>(objectType)

    /** Sends the same ID query as [getById] and decodes the membership result as a [Boolean]. */
    override suspend fun contains(id: IdType): Boolean = httpClient.get(
        buildStandardUrl(
            baseUrl,
            containsRouting,
            mapOf(
                idParameterName to idSerializer(id)
            )
        )
    ) {
        contentType(contentType)
    }.body(typeInfo = containsTypeInfo)

    /** Decodes the entire ID-to-object map from one response using [mapTypeInfo]. */
    override suspend fun getAll(): Map<IdType, ObjectType> = httpClient.get(
        buildStandardUrl(
            baseUrl,
            getAllRoute
        )
    ) {
        contentType(contentType)
    }.body(mapTypeInfo)

    /** Decodes the total as a [Long] without requesting any object pages. */
    override suspend fun count(): Long = httpClient.get(
        buildStandardUrl(
            baseUrl,
            countRouting
        )
    ) {
        contentType(contentType)
    }.body(typeInfo = countTypeInfo)
}

/**
 * Derives the response types for objects, pages and maps from [ObjectType] and [IdType].
 * [idSerializer] supplies the URL-safe ID query value.
 */
inline fun <reified ObjectType, reified IdType> KtorReadCRUDRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    contentType: ContentType,
    noinline idSerializer: suspend (IdType) -> String
) = KtorReadCRUDRepoClient<ObjectType, IdType>(
    baseUrl,
    httpClient,
    typeInfo<ObjectType>(),
    typeInfo<PaginationResult<ObjectType>>(),
    typeInfo<PaginationResult<IdType>>(),
    contentType,
    typeInfo<Map<IdType, ObjectType>>(),
    idSerializer
)

/**
 * Uses [idsSerializer] and [serialFormat] to produce text IDs and URL-encodes them for lookup and membership queries.
 */
inline fun <reified ObjectType, reified IdType> KtorReadCRUDRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<IdType>,
    serialFormat: StringFormat,
    contentType: ContentType,
) = KtorReadCRUDRepoClient<ObjectType, IdType>(baseUrl, httpClient, contentType) {
    serialFormat.encodeToString(idsSerializer, it).encodeURLParameter()
}

/** Uses [idsSerializer] and [serialFormat] to send binary IDs as hexadecimal query values. */
inline fun <reified ObjectType, reified IdType> KtorReadCRUDRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<IdType>,
    serialFormat: BinaryFormat,
    contentType: ContentType,
) = KtorReadCRUDRepoClient<ObjectType, IdType>(baseUrl, httpClient, contentType) {
    serialFormat.encodeHex(idsSerializer, it)
}
