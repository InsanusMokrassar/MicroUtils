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
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.utils.io.InternalAPI
import io.ktor.util.reflect.typeInfo
import kotlinx.serialization.*

/** Registers read routes. A supplied value filters keys and pairs even when [valueDeserializer] returns null. */
@OptIn(InternalAPI::class)
inline fun <reified Key, reified Value> Route.configureReadKeyValuesRepoRoutes (
    originalRepo: ReadKeyValuesRepo<Key, Value>,
    noinline keyDeserializer: suspend (String) -> Key,
    noinline valueDeserializer: suspend (String) -> Value
) {
    val paginationWithValuesTypeInfo = typeInfo<PaginationResult<Value>>()
    val paginationWithKeysTypeInfo = typeInfo<PaginationResult<Key>>()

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
        val keys = call.getQueryParameter(field = valueParameterName)?.let {
            originalRepo.keys(
                v = valueDeserializer(it),
                pagination = pagination,
                reversed = reversed
            )
        } ?: originalRepo.keys(
            pagination = pagination,
            reversed = reversed
        )

        call.respond(
            message = keys,
            typeInfo = paginationWithKeysTypeInfo
        )
    }

    get(containsRoute) {
        val key = keyDeserializer(
            call.getQueryParameterOrSendError(keyParameterName) ?: return@get
        )
        val contains = call.getQueryParameter(field = valueParameterName)?.let {
            originalRepo.contains(
                k = key,
                v = valueDeserializer(it)
            )
        } ?: originalRepo.contains(k = key)

        call.respond(message = contains)
    }

    get(countRoute) {
        val id = call.getQueryParameter(keyParameterName) ?.let {
            keyDeserializer(it)
        }
        call.respond(
            id ?.let { originalRepo.count(it) } ?: originalRepo.count()
        )
    }
}

/** Deserializes keys and values directly from Ktor's decoded query parameters, preserving literal percent escapes. */
inline fun <reified Key, reified Value> Route.configureReadKeyValuesRepoRoutes(
    originalRepo: ReadKeyValuesRepo<Key, Value>,
    keySerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: StringFormat
) = configureReadKeyValuesRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeFromString(
            deserializer = keySerializer,
            string = it
        )
    },
    {
        serialFormat.decodeFromString(
            deserializer = valueSerializer,
            string = it
        )
    }
)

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

