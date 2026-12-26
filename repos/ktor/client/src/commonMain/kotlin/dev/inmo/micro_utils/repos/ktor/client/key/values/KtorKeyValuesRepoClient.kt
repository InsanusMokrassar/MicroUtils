package dev.inmo.micro_utils.repos.ktor.client.key.values

import dev.inmo.micro_utils.ktor.client.createStandardWebsocketFlow
import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.ktor.common.one_to_many.onDataClearedRoute
import dev.inmo.micro_utils.repos.ktor.common.one_to_many.onNewValueRoute
import dev.inmo.micro_utils.repos.ktor.common.one_to_many.onValueRemovedRoute
import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.*

/**
 * Combines a reader and a writer through [DelegateBasedKeyValuesRepo]. The HTTP factories
 * read lists in pages and send each list mutation in one request. The server keeps the
 * first occurrence of each value per key in the supplied order.
 *
 * @param readDelegate Supplies pages, membership tests and counts for the stored lists.
 * @param writeDelegate Applies list changes and exposes addition, removal and clear events.
 */
class KtorKeyValuesRepoClient<Key, Value> (
    readDelegate: ReadKeyValuesRepo<Key, Value>,
    writeDelegate: WriteKeyValuesRepo<Key, Value>
) : KeyValuesRepo<Key, Value> by DelegateBasedKeyValuesRepo(
    readDelegate,
    writeDelegate
) {
    /** Creates both HTTP delegates and the default subscriptions for the same repository path. */
    companion object {
        /**
         * Uses [keySerializer] and [valueSerializer] for URL-safe query values. Ktor converts the HTTP
         * bodies independently. The default streams require the WebSockets plugin on [httpClient]
         * and open a separate connection per collector.
         */
        inline operator fun <reified Key : Any, reified Value : Any> invoke(
            baseUrl: String,
            httpClient: HttpClient,
            contentType: ContentType,
            noinline keySerializer: suspend (Key) -> String,
            onNewValue: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onNewValueRoute),
            ),
            onValueRemoved: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onValueRemovedRoute),
            ),
            onDataCleared: Flow<Key> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onDataClearedRoute),
            ),
            noinline valueSerializer: suspend (Value) -> String
        ) = KtorKeyValuesRepoClient(
            KtorReadKeyValuesRepoClient(
                baseUrl,
                httpClient,
                contentType,
                keySerializer,
                valueSerializer
            ),
            KtorWriteKeyValuesRepoClient(
                baseUrl,
                httpClient,
                contentType,
                onNewValue,
                onValueRemoved,
                onDataCleared
            )
        )
        /**
         * Uses [subpart] below [baseUrl] for queries, writes and default WebSocket subscriptions.
         * Explicit flows pass through unchanged.
         */
        inline operator fun <reified Key : Any, reified Value : Any> invoke(
            baseUrl: String,
            subpart: String,
            httpClient: HttpClient,
            contentType: ContentType,
            noinline keySerializer: suspend (Key) -> String,
            onNewValue: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, "$subpart/$onNewValueRoute"),
            ),
            onValueRemoved: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, "$subpart/$onValueRemovedRoute"),
            ),
            onDataCleared: Flow<Key> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, "$subpart/$onDataClearedRoute"),
            ),
            noinline valueSerializer: suspend (Value) -> String
        ) = KtorKeyValuesRepoClient(
            buildStandardUrl(baseUrl, subpart),
            httpClient,
            contentType,
            keySerializer,
            onNewValue,
            onValueRemoved,
            onDataCleared,
            valueSerializer
        )
    }
}

/**
 * URL-encodes the text produced by [serialFormat] for key and value queries.
 * Ktor handles list bodies with [contentType] and each event stream can be supplied separately.
 */
inline fun <reified Key : Any, reified Value : Any> KtorKeyValuesRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    contentType: ContentType,
    keySerializer: SerializationStrategy<Key>,
    valueSerializer: SerializationStrategy<Value>,
    serialFormat: StringFormat,
    onNewValue: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
        buildStandardUrl(baseUrl, onNewValueRoute),
    ),
    onValueRemoved: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
        buildStandardUrl(baseUrl, onValueRemovedRoute),
    ),
    onDataCleared: Flow<Key> = httpClient.createStandardWebsocketFlow(
        buildStandardUrl(baseUrl, onDataClearedRoute),
    ),
) = KtorKeyValuesRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    {
        serialFormat.encodeToString(keySerializer, it).encodeURLParameter()
    },
    onNewValue,
    onValueRemoved,
    onDataCleared
) {
    serialFormat.encodeToString(valueSerializer, it).encodeURLParameter()
}

/**
 * Uses hexadecimal strings for binary keys and values in queries.
 * Ktor handles list bodies with [contentType] and each event stream can be supplied separately.
 */
inline fun <reified Key : Any, reified Value : Any> KtorKeyValuesRepoClient(
    baseUrl: String,
    httpClient: HttpClient,
    contentType: ContentType,
    keySerializer: SerializationStrategy<Key>,
    valueSerializer: SerializationStrategy<Value>,
    serialFormat: BinaryFormat,
    onNewValue: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
        buildStandardUrl(baseUrl, onNewValueRoute),
    ),
    onValueRemoved: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
        buildStandardUrl(baseUrl, onValueRemovedRoute),
    ),
    onDataCleared: Flow<Key> = httpClient.createStandardWebsocketFlow(
        buildStandardUrl(baseUrl, onDataClearedRoute),
    ),
) = KtorKeyValuesRepoClient<Key, Value>(
    baseUrl,
    httpClient,
    contentType,
    {
        serialFormat.encodeHex(keySerializer, it)
    },
    onNewValue,
    onValueRemoved,
    onDataCleared
) {
    serialFormat.encodeHex(valueSerializer, it)
}
