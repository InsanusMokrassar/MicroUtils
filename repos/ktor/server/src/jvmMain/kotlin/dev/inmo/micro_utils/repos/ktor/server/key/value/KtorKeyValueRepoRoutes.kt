package dev.inmo.micro_utils.repos.ktor.server.key.value

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.KeyValueRepo
import io.ktor.server.routing.Route
import kotlinx.serialization.*

/**
 * Exposes [originalRepo] under this route through [configureReadKeyValueRepoRoutes] and
 * [configureWriteKeyValueRepoRoutes]. [idDeserializer] and [valueDeserializer] handle query
 * parameters. Ktor handles POST bodies and WebSocket event payloads separately.
 */
inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValueRepoRoutes (
    originalRepo: KeyValueRepo<Key, Value>,
    noinline idDeserializer: suspend (String) -> Key,
    noinline valueDeserializer: suspend (String) -> Value
) {
    configureReadKeyValueRepoRoutes(originalRepo, idDeserializer, valueDeserializer)
    configureWriteKeyValueRepoRoutes(originalRepo)
}

/**
 * Installs key-value queries, mutations and change streams with text keys and filters
 * decoded by [serialFormat] after Ktor has decoded the URL.
 */
inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValueRepoRoutes(
    originalRepo: KeyValueRepo<Key, Value>,
    idsSerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: StringFormat
) = configureKeyValueRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeFromString(idsSerializer, it)
    },
    {
        serialFormat.decodeFromString(valueSerializer, it)
    }
)

/**
 * Installs key-value queries, mutations and change streams with binary keys and filters
 * decoded from hexadecimal query values by [serialFormat].
 */
inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValueRepoRoutes(
    originalRepo: KeyValueRepo<Key, Value>,
    idsSerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: BinaryFormat
) = configureKeyValueRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeHex(idsSerializer, it)
    },
    {
        serialFormat.decodeHex(valueSerializer, it)
    }
)

