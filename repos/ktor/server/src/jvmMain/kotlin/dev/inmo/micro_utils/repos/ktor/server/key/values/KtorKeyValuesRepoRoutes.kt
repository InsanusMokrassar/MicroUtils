package dev.inmo.micro_utils.repos.ktor.server.key.values

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.*
import io.ktor.server.routing.Route
import kotlinx.serialization.*

/**
 * Exposes [originalRepo] under this route through [configureReadKeyValuesRepoRoutes] and
 * [configureWriteKeyValuesRepoRoutes]. [keyDeserializer] and [valueDeserializer] decode
 * query parameters. Ktor handles list bodies and WebSocket event payloads separately.
 */
inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValuesRepoRoutes (
    originalRepo: KeyValuesRepo<Key, Value>,
    noinline keyDeserializer: suspend (String) -> Key,
    noinline valueDeserializer: suspend (String) -> Value
) {
    configureReadKeyValuesRepoRoutes(originalRepo, keyDeserializer, valueDeserializer)
    configureWriteKeyValuesRepoRoutes(originalRepo)
}

/**
 * Installs one-to-many queries, mutations and change streams with text keys and values
 * decoded by [serialFormat] after Ktor has decoded the URL.
 */
inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValuesRepoRoutes(
    originalRepo: KeyValuesRepo<Key, Value>,
    keySerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: StringFormat
) = configureKeyValuesRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeFromString(keySerializer, it)
    },
    {
        serialFormat.decodeFromString(valueSerializer, it)
    }
)

/**
 * Installs one-to-many queries, mutations and change streams with binary keys and values
 * decoded from hexadecimal query values by [serialFormat].
 */
inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValuesRepoRoutes(
    originalRepo: KeyValuesRepo<Key, Value>,
    keySerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: BinaryFormat
) = configureKeyValuesRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeHex(keySerializer, it)
    },
    {
        serialFormat.decodeHex(valueSerializer, it)
    }
)

