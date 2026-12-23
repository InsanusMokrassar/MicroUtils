package dev.inmo.micro_utils.repos.ktor.client.key.value

import dev.inmo.micro_utils.ktor.client.createStandardWebsocketFlow
import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.ktor.common.key_value.onNewValueRoute
import dev.inmo.micro_utils.repos.ktor.common.key_value.onValueRemovedRoute
import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.*

/**
 * Combines a reader and writer through [DelegateBasedKeyValueRepo]. The inherited [clear]
 * operation repeatedly reads the first page of keys and sends it to the writer. With HTTP
 * delegates, clearing the repository can require multiple requests.
 *
 * @param readDelegate Supplies lookups, pages, counts and the full mapping.
 * @param writeDelegate Updates the same data and provides the assignment and removal streams.
 */
class KtorKeyValueRepoClient<Key, Value> (
    readDelegate: ReadKeyValueRepo<Key, Value>,
    writeDelegate: WriteKeyValueRepo<Key, Value>
) : KeyValueRepo<Key, Value> by DelegateBasedKeyValueRepo(
    readDelegate,
    writeDelegate
) {
    /** Creates both HTTP delegates and resolves their event routes relative to the repository URL. */
    companion object {
        /**
         * Uses [idSerializer] and [valueSerializer] for URL-safe query values. Ktor handles request
         * and response bodies separately. The default change streams require the WebSockets plugin
         * on [httpClient] and open one connection per collector.
         */
        inline operator fun <reified Key, reified Value> invoke(
            baseUrl: String,
            httpClient: HttpClient,
            contentType: ContentType,
            noinline idSerializer: suspend (Key) -> String,
            onNewValue: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onNewValueRoute),
            ),
            onValueRemoved: Flow<Key> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onValueRemovedRoute),
            ),
            noinline valueSerializer: suspend (Value) -> String
        ) = KtorKeyValueRepoClient(
            KtorReadKeyValueRepoClient(
                baseUrl, httpClient, contentType, idSerializer, valueSerializer
            ),
            KtorWriteKeyValueRepoClient(
                baseUrl,
                httpClient,
                contentType,
                onNewValue,
                onValueRemoved
            )
        )
        /**
         * Places the read, write and default event routes under [subpart] at [baseUrl].
         * Explicit [onNewValue] and [onValueRemoved] flows pass through unchanged.
         */
        inline operator fun <reified Key, reified Value> invoke(
            baseUrl: String,
            subpart: String,
            httpClient: HttpClient,
            contentType: ContentType,
            noinline idSerializer: suspend (Key) -> String,
            onNewValue: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, "$subpart/$onNewValueRoute"),
            ),
            onValueRemoved: Flow<Key> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, "$subpart/$onValueRemovedRoute"),
            ),
            noinline valueSerializer: suspend (Value) -> String
        ) = KtorKeyValueRepoClient(
            buildStandardUrl(baseUrl, subpart),
            httpClient,
            contentType,
            idSerializer,
            onNewValue,
            onValueRemoved,
            valueSerializer
        )
    }
}

/**
 * Serializes keys and filter values as text with [serialFormat], then URL-encodes each query value.
 * Write requests still use Ktor body conversion with [contentType].
 */
inline fun <reified Key, reified Value> KtorKeyValueRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    contentType: ContentType,
    idSerializer: SerializationStrategy<Key>,
    valueSerializer: SerializationStrategy<Value>,
    serialFormat: StringFormat,
) = KtorKeyValueRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    {
        serialFormat.encodeToString(idSerializer, it).encodeURLParameter()
    }
) {
    serialFormat.encodeToString(valueSerializer, it).encodeURLParameter()
}

/**
 * Encodes binary keys and filter values as hexadecimal query strings with [serialFormat].
 * Write requests still use Ktor body conversion with [contentType].
 */
inline fun <reified Key, reified Value> KtorKeyValueRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    contentType: ContentType,
    idSerializer: SerializationStrategy<Key>,
    valueSerializer: SerializationStrategy<Value>,
    serialFormat: BinaryFormat,
) = KtorKeyValueRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    {
        serialFormat.encodeHex(idSerializer, it)
    }
) {
    serialFormat.encodeHex(valueSerializer, it)
}
