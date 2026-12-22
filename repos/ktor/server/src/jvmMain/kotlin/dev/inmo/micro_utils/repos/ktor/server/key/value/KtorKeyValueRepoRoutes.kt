package dev.inmo.micro_utils.repos.ktor.server.key.value

import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.KeyValueRepo
import io.ktor.server.routing.Route
import kotlinx.serialization.*

inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValueRepoRoutes (
    originalRepo: KeyValueRepo<Key, Value>,
    noinline idDeserializer: suspend (String) -> Key,
    noinline valueDeserializer: suspend (String) -> Value
) {
    configureReadKeyValueRepoRoutes(originalRepo, idDeserializer, valueDeserializer)
    configureWriteKeyValueRepoRoutes(originalRepo)
}

/** Deserializes keys and values directly from Ktor's decoded query parameters, preserving literal percent escapes. */
inline fun <reified Key : Any, reified Value : Any> Route.configureKeyValueRepoRoutes(
    originalRepo: KeyValueRepo<Key, Value>,
    idsSerializer: DeserializationStrategy<Key>,
    valueSerializer: DeserializationStrategy<Value>,
    serialFormat: StringFormat
) = configureKeyValueRepoRoutes(
    originalRepo,
    {
        serialFormat.decodeFromString(
            deserializer = idsSerializer,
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

