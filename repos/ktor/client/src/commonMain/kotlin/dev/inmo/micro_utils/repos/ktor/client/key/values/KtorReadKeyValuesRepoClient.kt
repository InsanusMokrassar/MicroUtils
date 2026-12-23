package dev.inmo.micro_utils.repos.ktor.client.key.values

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import dev.inmo.micro_utils.repos.ktor.client.containsTypeInfo
import dev.inmo.micro_utils.repos.ktor.client.countTypeInfo
import dev.inmo.micro_utils.repos.ktor.common.*
import dev.inmo.micro_utils.repos.ktor.common.one_to_many.*
import dev.inmo.micro_utils.repos.ktor.common.reversedParameterName
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.*
import io.ktor.util.reflect.TypeInfo
import io.ktor.util.reflect.typeInfo
import kotlinx.serialization.*

/**
 * Reads ordered value lists and distinct key pages through HTTP GET. The inherited [getAll]
 * operations assemble results from successive requests. A concurrent write can affect later pages.
 *
 * @param baseUrl Root of the one-to-many routes, without a trailing slash.
 * @param httpClient Client configured to decode the server's response bodies.
 * @param contentType Content type set on each request.
 * @param paginationResultValuesTypeInfo Response type for pages of a single key's values.
 * @param paginationResultKeysTypeInfo Response type for filtered and unfiltered key pages.
 * @param keySerializer Encodes keys as URL-safe query values.
 * @param valueSerializer Encodes value filters and membership arguments as URL-safe query values.
 */
class KtorReadKeyValuesRepoClient<Key, Value>(
    private val baseUrl: String,
    private val httpClient: HttpClient,
    private val contentType: ContentType,
    private val paginationResultValuesTypeInfo: TypeInfo,
    private val paginationResultKeysTypeInfo: TypeInfo,
    private val keySerializer: suspend (Key) -> String,
    private val valueSerializer: suspend (Value) -> String
) : ReadKeyValuesRepo<Key, Value> {
    /** Sends [pagination] and [reversed] to page the list for [k], preserving duplicate entries. */
    override suspend fun get(
        k: Key,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Value> = httpClient.get(
        buildStandardUrl(
            baseUrl,
            getRoute,
            pagination.asUrlQueryParts + (reversedParameterName to reversed.toString()) + (keyParameterName to keySerializer(k))
        )
    ) {
        contentType(contentType)
    }.body(paginationResultValuesTypeInfo)

    /** Pages the unfiltered keys in the direction selected by [reversed]. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<Key> = httpClient.get(
        buildStandardUrl(
            baseUrl,
            keysRoute,
            pagination.asUrlQueryParts + (reversedParameterName to reversed.toString())
        )
    ) {
        contentType(contentType)
    }.body(paginationResultKeysTypeInfo)

    /** Includes a value parameter even for a serialized null so the server selects the filtered key query. */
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
    }.body(paginationResultKeysTypeInfo)

    /** Omits the value parameter and decodes membership of [k] as a [Boolean]. */
    override suspend fun contains(k: Key): Boolean = httpClient.get(
        buildStandardUrl(
            baseUrl,
            containsRoute,
            keyParameterName to keySerializer(k)
        )
    ) {
        contentType(contentType)
    }.body(typeInfo = containsTypeInfo)

    /** Sends both query parameters and decodes membership of [v] in the list for [k] as a [Boolean]. */
    override suspend fun contains(k: Key, v: Value): Boolean = httpClient.get(
        buildStandardUrl(
            baseUrl,
            containsRoute,
            keyParameterName to keySerializer(k),
            valueParameterName to valueSerializer(v)
        )
    ) {
        contentType(contentType)
    }.body(typeInfo = containsTypeInfo)

    /** Omits the key parameter and decodes the total number of stored value occurrences as a [Long]. */
    override suspend fun count(): Long = httpClient.get(
        buildStandardUrl(
            baseUrl,
            countRouting
        )
    ) {
        contentType(contentType)
    }.body(typeInfo = countTypeInfo)

    /** Decodes the length of the list for [k] as a [Long], including duplicate occurrences. */
    override suspend fun count(k: Key): Long = httpClient.get(
        buildStandardUrl(
            baseUrl,
            countRouting,
            keyParameterName to keySerializer(k),
        )
    ) {
        contentType(contentType)
    }.body(typeInfo = countTypeInfo)
}

/** Derives key and value page types from [Key] and [Value]. Both serializers supply URL-safe query values. */
inline fun <reified Key, reified Value> KtorReadKeyValuesRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    contentType: ContentType,
    noinline keySerializer: suspend (Key) -> String,
    noinline valueSerializer: suspend (Value) -> String
) = KtorReadKeyValuesRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    typeInfo<PaginationResult<Value>>(),
    typeInfo<PaginationResult<Key>>(),
    keySerializer,
    valueSerializer
)

/** Serializes key and value queries using [serialFormat] and URL-encodes the resulting text. */
inline fun <reified Key, reified Value> KtorReadKeyValuesRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<Key>,
    valueSerializer: KSerializer<Value>,
    serialFormat: StringFormat,
    contentType: ContentType,
) = KtorReadKeyValuesRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    {
        serialFormat.encodeToString(idsSerializer, it).encodeURLParameter()
    }
) {
    serialFormat.encodeToString(valueSerializer, it).encodeURLParameter()
}

/** Serializes key and value queries using [serialFormat] and sends the bytes as hexadecimal strings. */
inline fun <reified Key, reified Value> KtorReadKeyValuesRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    idsSerializer: KSerializer<Key>,
    valuesSerializer: KSerializer<Value>,
    serialFormat: BinaryFormat,
    contentType: ContentType,
) = KtorReadKeyValuesRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    {
        serialFormat.encodeHex(idsSerializer, it)
    }
) {
    serialFormat.encodeHex(valuesSerializer, it)
}
