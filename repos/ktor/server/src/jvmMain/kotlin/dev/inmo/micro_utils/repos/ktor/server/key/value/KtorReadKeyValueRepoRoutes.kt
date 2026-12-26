package dev.inmo.micro_utils.repos.ktor.server.key.value

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.ktor.server.*
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.extractPagination
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.ktor.common.*
import dev.inmo.micro_utils.repos.ktor.common.containsRoute
import dev.inmo.micro_utils.repos.ktor.common.countRoute
import dev.inmo.micro_utils.repos.ktor.common.keyParameterName
import dev.inmo.micro_utils.repos.ktor.common.key_value.*
import dev.inmo.micro_utils.repos.ktor.common.reversedParameterName
import io.ktor.http.*
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.utils.io.InternalAPI
import io.ktor.util.reflect.typeInfo
import kotlinx.serialization.*

/**
 * Registers GET handlers for lookup, membership, key and value pages, the full map and count.
 * Registration captures the response types, including both type arguments of the full map.
 * Lookup and membership pass the URL-decoded `key` to [idDeserializer], returning HTTP 400
 * if the parameter is missing. A null lookup result becomes HTTP 204 No Content.
 *
 * Pages use `ppage`, `psize` and an optional `reversed` flag that defaults to false.
 * The keys route uses a filter only when [valueDeserializer] returns a non-null value.
 */
@OptIn(InternalAPI::class)
inline fun <reified Key, reified Value> Route.configureReadKeyValueRepoRoutes (
    originalRepo: ReadKeyValueRepo<Key, Value>,
    noinline idDeserializer: suspend (String) -> Key,
    noinline valueDeserializer: suspend (String) -> Value
) {
    val valueTypeInfo = typeInfo<Value>()
    val paginationWithValuesTypeInfo = typeInfo<PaginationResult<Value>>()
    val paginationWithKeysTypeInfo = typeInfo<PaginationResult<Key>>()
    val containsTypeInfo = typeInfo<Boolean>()
    val mapTypeInfo = typeInfo<Map<Key, Value>>()
    val countTypeInfo = typeInfo<Long>()

    get(getRoute) {
        val key = idDeserializer(
            call.getQueryParameterOrSendError(keyParameterName) ?: return@get
        )

        originalRepo.get(key) ?.let {
            call.respond(
                message = it,
                typeInfo = valueTypeInfo
            )
        } ?: call.respond(HttpStatusCode.NoContent)
    }

    get(valuesRoute) {
        val pagination = call.request.queryParameters.extractPagination
        val reversed = call.getQueryParameter(reversedParameterName) ?.toBoolean() ?: false

        call.respond(
            originalRepo.values(pagination, reversed),
            paginationWithValuesTypeInfo
        )
    }

    get(keysRoute) {
        val pagination = call.request.queryParameters.extractPagination
        val reversed = call.getQueryParameter(reversedParameterName) ?.toBoolean() ?: false
        val value = call.getQueryParameter(valueParameterName) ?.let {
            valueDeserializer(it)
        }

        call.respond(
            value ?.let { originalRepo.keys(value, pagination, reversed) } ?: originalRepo.keys(pagination, reversed),
            paginationWithKeysTypeInfo
        )
    }

    get(containsRoute) {
        val key = idDeserializer(
            call.getQueryParameterOrSendError(keyParameterName) ?: return@get
        )

        call.respond(
            message = originalRepo.contains(key = key),
            typeInfo = containsTypeInfo
        )
    }

    get(getAllRoute) {
        call.respond(
            message = originalRepo.getAll(),
            typeInfo = mapTypeInfo
        )
    }

    get(countRoute) {
        call.respond(
            message = originalRepo.count(),
            typeInfo = countTypeInfo
        )
    }
}

/** Installs read routes that deserialize text keys and value filters with [serialFormat] after URL decoding. */
inline fun <reified Key, reified Value> Route.configureReadKeyValueRepoRoutes(
    originalRepo: ReadKeyValueRepo<Key, Value>,
    idsSerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: StringFormat
) = configureReadKeyValueRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeFromString(idsSerializer, it)
    },
    {
        serialFormat.decodeFromString(valueSerializer, it)
    }
)

/** Installs read routes that use [serialFormat] to decode hexadecimal binary keys and value filters. */
inline fun <reified Key, reified Value> Route.configureReadKeyValueRepoRoutes(
    originalRepo: ReadKeyValueRepo<Key, Value>,
    idsSerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: BinaryFormat
) = configureReadKeyValueRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeHex(idsSerializer, it)
    },
    {
        serialFormat.decodeHex(valueSerializer, it)
    }
)

