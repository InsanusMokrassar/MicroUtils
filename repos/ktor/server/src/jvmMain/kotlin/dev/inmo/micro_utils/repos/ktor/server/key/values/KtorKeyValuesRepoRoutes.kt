package dev.inmo.micro_utils.repos.ktor.server.key.values

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.*
import io.ktor.server.routing.Route
import kotlinx.serialization.*

inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValuesRepoRoutes (
    originalRepo: KeyValuesRepo<Key, Value>,
    noinline keyDeserializer: suspend (String) -> Key,
    noinline valueDeserializer: suspend (String) -> Value
) {
    configureReadKeyValuesRepoRoutes(originalRepo, keyDeserializer, valueDeserializer)
    configureWriteKeyValuesRepoRoutes(originalRepo)
}

/** Deserializes keys and values directly from Ktor's decoded query parameters, preserving literal percent escapes. */
inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValuesRepoRoutes(
    originalRepo: KeyValuesRepo<Key, Value>,
    keySerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: StringFormat
) = configureKeyValuesRepoRoutes(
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

