package dev.inmo.micro_utils.repos.ktor.client.key.value

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.ktor.client.containsTypeInfo
import dev.inmo.micro_utils.repos.ktor.client.countTypeInfo
import dev.inmo.micro_utils.repos.ktor.common.*
import dev.inmo.micro_utils.repos.ktor.common.containsRoute
import dev.inmo.micro_utils.repos.ktor.common.keyParameterName
import dev.inmo.micro_utils.repos.ktor.common.key_value.*
import dev.inmo.micro_utils.repos.ktor.common.reversedParameterName
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.get
import io.ktor.http.*
import io.ktor.util.reflect.TypeInfo
import io.ktor.util.reflect.typeInfo
import kotlinx.serialization.*

/**
 * Requests individual values, pages or the entire mapping from the server by HTTP GET.
 * Only [get] explicitly enables status validation. Other reads use the client's validation settings.
 *
 * @param baseUrl Root of the key-value routes, without a trailing slash.
 * @param httpClient Client configured to decode the server's response bodies.
 * @param contentType Content type set on each request.
 * @param objectType Response type for a single value.
 * @param paginationResultObjectsTypeInfo Response type for value pages.
 * @param paginationResultIdsTypeInfo Response type for both filtered and unfiltered key pages.
 * @param mapKeyValueTypeInfo Response type for the full key-value map.
 * @param idSerializer Encodes lookup keys as URL-safe query values.
 * @param valueSerializer Encodes the optional filter for [keys] as a URL-safe query value.
 */
class KtorReadKeyValueRepoClient<Key, Value>(
    private val baseUrl: String,
    private val httpClient: HttpClient,
    private val contentType: ContentType,
    private val objectType: TypeInfo,
    private val paginationResultObjectsTypeInfo: TypeInfo,
    private val paginationResultIdsTypeInfo: TypeInfo,
    private val mapKeyValueTypeInfo: TypeInfo,
    private val idSerializer: suspend (Key) -> String,
    private val valueSerializer: suspend (Value) -> String
) : ReadKeyValueRepo<Key, Value> {
    /**
     * Requests the value for [k] with Ktor status validation enabled.
     *
     * @return The decoded value, or `null` for HTTP 204 No Content. Use [contains] to check membership separately.
     */
    override suspend fun get(k: Key): Value? = httpClient.get(
        buildStandardUrl(
            baseUrl,
            getRoute,
            mapOf(
                keyParameterName to idSerializer(k)
            )
        )
    ) {
        expectSuccess = true
        contentType(contentType)
    }.takeIf { it.status != HttpStatusCode.NoContent } ?.body<Value>(objectType)

    /** Uses the same key serialization as [get] and decodes the membership result as a [Boolean]. */
    override suspend fun contains(key: Key): Boolean = httpClient.get(
        buildStandardUrl(
            baseUrl,
            containsRoute,
            keyParameterName to idSerializer(key)
        )
    ) {
        contentType(contentType)
    }.body(typeInfo = containsTypeInfo)

    /** Decodes the complete server mapping from one response using [mapKeyValueTypeInfo]. */
    override suspend fun getAll(): Map<Key, Value> = httpClient.get(
        buildStandardUrl(
            baseUrl,
            getAllRoute
        )
    ) {
        contentType(contentType)
    }.body(mapKeyValueTypeInfo)

    /** Requests a value page with [reversed] and [pagination], preserving the server's order and total. */
    override suspend fun values(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> = httpClient.get(
        buildStandardUrl(baseUrl, valuesRoute, pagination.asUrlQueryParts + (reversedParameterName to reversed.toString()))
    ) {
        contentType(contentType)
    }.body(paginationResultObjectsTypeInfo)

    /** Requests a key page without a value filter. The server applies [reversed] and [pagination]. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = httpClient.get(
        buildStandardUrl(baseUrl, keysRoute, pagination.asUrlQueryParts + (reversedParameterName to reversed.toString()))
    ) {
        contentType(contentType)
    }.body(paginationResultIdsTypeInfo)

    /**
     * Sends the serialized [v] with the paging parameters. The standard key-value route
     * returns unfiltered keys when this parameter decodes to null.
     */
    override suspend fun keys(
        v: Value,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = httpClient.get(
        buildStandardUrl(
            baseUrl,
            keysRoute,
            pagination.asUrlQueryParts + (reversedParameterName to reversed.toString()) + (valueParameterName to valueSerializer(v))
        )
    ) {
        contentType(contentType)
    }.body(paginationResultIdsTypeInfo)

    /** Decodes the entry count as a [Long] without transferring the keys or values. */
    override suspend fun count(): Long = httpClient.get(
        buildStandardUrl(
            baseUrl,
            dev.inmo.micro_utils.repos.ktor.common.countRoute
        )
    ) {
        contentType(contentType)
    }.body(typeInfo = countTypeInfo)
}

/**
 * Derives response types from [Key] and [Value]. [idSerializer] and [valueSerializer]
 * must each produce a URL-safe query value.
 */
inline fun <reified Key, reified Value> KtorReadKeyValueRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    contentType: ContentType,
    noinline idSerializer: suspend (Key) -> String,
    noinline valueSerializer: suspend (Value) -> String
) = KtorReadKeyValueRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    typeInfo<Value>(),
    typeInfo<PaginationResult<Value>>(),
    typeInfo<PaginationResult<Key>>(),
    typeInfo<Map<Key, Value>>(),
    idSerializer,
    valueSerializer
)

/** Serializes lookup keys and filter values with [serialFormat] and URL-encodes the resulting text. */
inline fun <reified Key, reified Value> KtorReadKeyValueRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<Key>,
    valueSerializer: KSerializer<Value>,
    serialFormat: StringFormat,
    contentType: ContentType,
) = KtorReadKeyValueRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    {
        serialFormat.encodeToString(idsSerializer, it).encodeURLParameter()
    }
) {
    serialFormat.encodeToString(valueSerializer, it).encodeURLParameter()
}

/** Serializes lookup keys and filter values with [serialFormat] and sends the bytes as hexadecimal strings. */
inline fun <reified Key, reified Value> KtorReadKeyValueRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<Key>,
    valuesSerializer: KSerializer<Value>,
    serialFormat: BinaryFormat,
    contentType: ContentType,
) = KtorReadKeyValueRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    {
        serialFormat.encodeHex(idsSerializer, it)
    }
) {
    serialFormat.encodeHex(valuesSerializer, it)
}
