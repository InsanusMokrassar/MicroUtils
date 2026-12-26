package dev.inmo.micro_utils.repos.ktor.server.key.values

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.ktor.server.*
import dev.inmo.micro_utils.pagination.PaginationResult
import dev.inmo.micro_utils.pagination.extractPagination
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import dev.inmo.micro_utils.repos.ktor.common.*
import dev.inmo.micro_utils.repos.ktor.common.containsRoute
import dev.inmo.micro_utils.repos.ktor.common.countRoute
import dev.inmo.micro_utils.repos.ktor.common.one_to_many.*
import io.ktor.server.application.call
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.utils.io.InternalAPI
import io.ktor.util.reflect.typeInfo
import kotlinx.serialization.*

/**
 * Registers GET handlers for value pages, key pages, membership and counts. Reading a list
 * or checking membership requires a `key` and returns HTTP 400 if it is absent. Pages use
 * `ppage`, `psize` and an optional `reversed` flag that defaults to false.
 * Registration captures the response types for pages, Boolean membership results and Long counts.
 *
 * The presence of `value` selects filtered keys or pair membership even if [valueDeserializer]
 * decodes the parameter to null. Count uses the supplied key when [keyDeserializer] returns
 * a non-null key and otherwise returns the total number of distinct key-value pairs.
 */
@OptIn(InternalAPI::class)
inline fun <reified Key, reified Value> Route.configureReadKeyValuesRepoRoutes (
    originalRepo: ReadKeyValuesRepo<Key, Value>,
    noinline keyDeserializer: suspend (String) -> Key,
    noinline valueDeserializer: suspend (String) -> Value
) {
    val paginationWithValuesTypeInfo = typeInfo<PaginationResult<Value>>()
    val paginationWithKeysTypeInfo = typeInfo<PaginationResult<Key>>()
    val containsTypeInfo = typeInfo<Boolean>()
    val countTypeInfo = typeInfo<Long>()

    get(getRoute) {
        val key = keyDeserializer(
            call.getQueryParameterOrSendError(keyParameterName) ?: return@get
        )
        val pagination = call.request.queryParameters.extractPagination
        val reversed = call.getQueryParameter(reversedParameterName) ?.toBoolean() ?: false

        call.respond(
            originalRepo.get(key, pagination, reversed),
            paginationWithValuesTypeInfo
        )
    }

    get(keysRoute) {
        val pagination = call.request.queryParameters.extractPagination
        val reversed = call.getQueryParameter(reversedParameterName) ?.toBoolean() ?: false
        val keys = call.getQueryParameter(valueParameterName) ?.let {
            originalRepo.keys(valueDeserializer(it), pagination, reversed)
        } ?: originalRepo.keys(pagination, reversed)

        call.respond(
            keys,
            paginationWithKeysTypeInfo
        )
    }

    get(containsRoute) {
        val key = keyDeserializer(
            call.getQueryParameterOrSendError(keyParameterName) ?: return@get
        )
        val contains = call.getQueryParameter(valueParameterName) ?.let {
            originalRepo.contains(key, valueDeserializer(it))
        } ?: originalRepo.contains(key)

        call.respond(
            message = contains,
            typeInfo = containsTypeInfo
        )
    }

    get(countRoute) {
        val id = call.getQueryParameter(keyParameterName) ?.let {
            keyDeserializer(it)
        }

        call.respond(
            message = id ?.let {
                originalRepo.count(k = it)
            } ?: originalRepo.count(),
            typeInfo = countTypeInfo
        )
    }
}

/** Installs read routes that deserialize URL-decoded keys and values as text with [serialFormat]. */
inline fun <reified Key, reified Value> Route.configureReadKeyValuesRepoRoutes(
    originalRepo: ReadKeyValuesRepo<Key, Value>,
    keySerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: StringFormat
) = configureReadKeyValuesRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeFromString(keySerializer, it)
    },
    {
        serialFormat.decodeFromString(valueSerializer, it)
    }
)

/** Installs read routes that deserialize hexadecimal keys and values with the binary [serialFormat]. */
inline fun <reified Key, reified Value> Route.configureReadKeyValuesRepoRoutes(
    originalRepo: ReadKeyValuesRepo<Key, Value>,
    keySerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: BinaryFormat
) = configureReadKeyValuesRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeHex(keySerializer, it)
    },
    {
        serialFormat.decodeHex(valueSerializer, it)
    }
)

