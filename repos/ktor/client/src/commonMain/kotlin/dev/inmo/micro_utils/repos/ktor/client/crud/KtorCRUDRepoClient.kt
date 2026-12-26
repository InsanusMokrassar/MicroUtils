package dev.inmo.micro_utils.repos.ktor.client.crud

import dev.inmo.micro_utils.ktor.client.createStandardWebsocketFlow
import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.ktor.common.crud.deletedObjectsIdsFlowRouting
import dev.inmo.micro_utils.repos.ktor.common.crud.newObjectsFlowRouting
import dev.inmo.micro_utils.repos.ktor.common.crud.updatedObjectsFlowRouting
import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.http.encodeURLParameter
import io.ktor.util.reflect.TypeInfo
import io.ktor.util.reflect.typeInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.*

/**
 * Combines a reader and a writer through [DelegateBasedCRUDRepo]. The HTTP factories use
 * [KtorReadCRUDRepoClient] for queries and [KtorWriteCrudRepoClient] for mutations and events.
 *
 * @param readDelegate Supplies object lookups, pages, counts and the full ID mapping.
 * @param writeDelegate Applies changes to the same data and provides the three change streams.
 */
class KtorCRUDRepoClient<ObjectType, IdType, InputValue> (
    readDelegate: ReadCRUDRepo<ObjectType, IdType>,
    writeDelegate: WriteCRUDRepo<ObjectType, IdType, InputValue>
) : CRUDRepo<ObjectType, IdType, InputValue> by DelegateBasedCRUDRepo(
    readDelegate,
    writeDelegate
) {
    /** Builds both delegates with a shared HTTP client and matching route paths. */
    companion object {
        /**
         * Creates a CRUD client at [baseUrl]. [idSerializer] must produce a URL-safe query value.
         * Ktor handles the request and response bodies separately. The default streams require the
         * WebSockets plugin and open a connection per collector. Supply flows to override them individually.
         */
        inline operator fun <reified ObjectType, reified IdType, reified InputValue> invoke(
            baseUrl: String,
            httpClient: HttpClient,
            contentType: ContentType,
            newObjectsFlow: Flow<ObjectType> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, newObjectsFlowRouting),
            ),
            updatedObjectsFlow: Flow<ObjectType> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, updatedObjectsFlowRouting),
            ),
            deletedObjectsIdsFlow: Flow<IdType> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, deletedObjectsIdsFlowRouting),
            ),
            noinline idSerializer: suspend (IdType) -> String
        ) = KtorCRUDRepoClient(
            KtorReadCRUDRepoClient(
                baseUrl,
                httpClient,
                typeInfo<ObjectType>(),
                typeInfo<PaginationResult<ObjectType>>(),
                typeInfo<PaginationResult<IdType>>(),
                contentType,
                typeInfo<Map<IdType, ObjectType>>(),
                idSerializer
            ),
            KtorWriteCrudRepoClient<ObjectType, IdType, InputValue>(
                baseUrl,
                httpClient,
                contentType,
                newObjectsFlow,
                updatedObjectsFlow,
                deletedObjectsIdsFlow
            )
        )

        /**
         * Uses [subpart] below [baseUrl] for all HTTP calls and default WebSocket subscriptions.
         * Supplied flows are passed to the writer unchanged.
         */
        inline operator fun <reified ObjectType, reified IdType, reified InputValue> invoke(
            baseUrl: String,
            subpart: String,
            httpClient: HttpClient,
            contentType: ContentType,
            newObjectsFlow: Flow<ObjectType> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, "$subpart/$newObjectsFlowRouting"),
            ),
            updatedObjectsFlow: Flow<ObjectType> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, "$subpart/$updatedObjectsFlowRouting"),
            ),
            deletedObjectsIdsFlow: Flow<IdType> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, "$subpart/$deletedObjectsIdsFlowRouting"),
            ),
            noinline idSerializer: suspend (IdType) -> String
        ) = KtorCRUDRepoClient<ObjectType, IdType, InputValue>(
            buildStandardUrl(baseUrl, subpart),
            httpClient,
            contentType,
            newObjectsFlow,
            updatedObjectsFlow,
            deletedObjectsIdsFlow,
            idSerializer
        )
    }
}

/**
 * Creates a CRUD client that serializes query IDs with [serialFormat] and [idsSerializer],
 * then URL-encodes the resulting text. Ktor handles bodies using [httpClient].
 */
inline fun <reified ObjectType, reified IdType, reified InputValue> KtorCRUDRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<IdType>,
    serialFormat: StringFormat,
    contentType: ContentType,
) = KtorCRUDRepoClient<ObjectType, IdType, InputValue>(baseUrl, httpClient, contentType) {
    serialFormat.encodeToString(idsSerializer, it).encodeURLParameter()
}

/**
 * Creates a CRUD client that sends query IDs as hexadecimal strings of the bytes
 * produced by [serialFormat] and [idsSerializer].
 */
inline fun <reified ObjectType, reified IdType, reified InputValue> KtorCRUDRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<IdType>,
    serialFormat: BinaryFormat,
    contentType: ContentType,
) = KtorCRUDRepoClient<ObjectType, IdType, InputValue>(baseUrl, httpClient, contentType) {
    serialFormat.encodeHex(idsSerializer, it)
}


/**
 * Prefixes HTTP and default event routes with [subpart]. [idSerializer] supplies the
 * URL-safe ID query value used by the reader.
 */
inline fun <reified ObjectType, reified IdType, reified InputValue> KtorCRUDRepoClient(
    baseUrl: String,
    subpart: String,
    httpClient: HttpClient,
    contentType: ContentType,
    newObjectsFlow: Flow<ObjectType> = httpClient.createStandardWebsocketFlow(
        buildStandardUrl(baseUrl, "$subpart/$newObjectsFlowRouting"),
    ),
    updatedObjectsFlow: Flow<ObjectType> = httpClient.createStandardWebsocketFlow(
        buildStandardUrl(baseUrl, "$subpart/$updatedObjectsFlowRouting"),
    ),
    deletedObjectsIdsFlow: Flow<IdType> = httpClient.createStandardWebsocketFlow(
        buildStandardUrl(baseUrl, "$subpart/$deletedObjectsIdsFlowRouting"),
    ),
    noinline idSerializer: suspend (IdType) -> String
) = KtorCRUDRepoClient<ObjectType, IdType, InputValue>(
    buildStandardUrl(baseUrl, subpart),
    httpClient,
    contentType,
    newObjectsFlow,
    updatedObjectsFlow,
    deletedObjectsIdsFlow,
    idSerializer
)

/** Uses the repository at [subpart] with URL-encoded text IDs for queries and default WebSocket streams. */
inline fun <reified ObjectType, reified IdType, reified InputValue> KtorCRUDRepoClient(
    baseUrl: String,
    subpart: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<IdType>,
    serialFormat: StringFormat,
    contentType: ContentType,
) = KtorCRUDRepoClient<ObjectType, IdType, InputValue>(buildStandardUrl(baseUrl, subpart), httpClient, idsSerializer, serialFormat, contentType)

/** Uses the repository at [subpart] with hexadecimal binary IDs for queries and default WebSocket streams. */
inline fun <reified ObjectType, reified IdType, reified InputValue> KtorCRUDRepoClient(
    baseUrl: String,
    subpart: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<IdType>,
    serialFormat: BinaryFormat,
    contentType: ContentType,
) = KtorCRUDRepoClient<ObjectType, IdType, InputValue>(buildStandardUrl(baseUrl, subpart), httpClient, idsSerializer, serialFormat, contentType)
