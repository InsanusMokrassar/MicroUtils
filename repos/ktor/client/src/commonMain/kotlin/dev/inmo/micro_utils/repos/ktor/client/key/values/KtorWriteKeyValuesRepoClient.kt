package dev.inmo.micro_utils.repos.ktor.client.key.values

import dev.inmo.micro_utils.ktor.client.createStandardWebsocketFlow
import dev.inmo.micro_utils.ktor.client.throwOnUnsuccess
import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.ktor.common.one_to_many.*
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.http.*
import io.ktor.utils.io.InternalAPI
import io.ktor.util.reflect.TypeInfo
import io.ktor.util.reflect.typeInfo
import kotlinx.coroutines.flow.Flow

/**
 * Sends one POST request per list operation and requires a 2xx response. Change notifications
 * come from the supplied flows independently of the HTTP acknowledgements.
 *
 * @param baseUrl Root of the one-to-many routes, without a trailing slash.
 * @param httpClient Client configured to serialize request bodies.
 * @param contentType Content type of the posted keys, values and maps.
 * @param onNewValue Source of newly stored pairs.
 * @param onValueRemoved Source of removed pairs.
 * @param onDataCleared Source of keys whose lists were cleared.
 * @param keyTypeInfo Body type for clearing one key.
 * @param valueTypeInfo Body type for removal or clearing by value.
 * @param keyToValuesMapTypeInfo Body type for appending, replacing or removing lists of values.
 */
class KtorWriteKeyValuesRepoClient<Key : Any, Value : Any>(
    private val baseUrl: String,
    private val httpClient: HttpClient,
    private val contentType: ContentType,
    /** New occurrences reported by the configured source, including repeated pairs. */
    override val onNewValue: Flow<Pair<Key, Value>>,
    /** Individual removals reported by the event source. The client performs no local matching. */
    override val onValueRemoved: Flow<Pair<Key, Value>>,
    /** Whole-list removals reported by key, separate from individual pair events. */
    override val onDataCleared: Flow<Key>,
    private val keyTypeInfo: TypeInfo,
    private val valueTypeInfo: TypeInfo,
    private val keyToValuesMapTypeInfo: TypeInfo
) : WriteKeyValuesRepo<Key, Value> {

    /** Posts [toAdd] as a map of ordered lists so each occurrence can be appended on the server. */
    @OptIn(InternalAPI::class)
    override suspend fun add(toAdd: Map<Key, List<Value>>) {
        httpClient.post(
            buildStandardUrl(baseUrl, addRoute)
        ) {
            body = toAdd
            bodyType = keyToValuesMapTypeInfo
            contentType(contentType)
        }.throwOnUnsuccess { "Unable to add $toAdd" }
    }

    /** Posts the requested values per key for removal of all matching occurrences. */
    @OptIn(InternalAPI::class)
    override suspend fun remove(toRemove: Map<Key, List<Value>>) {
        httpClient.post(
            buildStandardUrl(baseUrl, removeRoute)
        ) {
            body = toRemove
            bodyType = keyToValuesMapTypeInfo
            contentType(contentType)
        }.throwOnUnsuccess { "Unable to remove $toRemove" }
    }

    /** Posts [v] to remove its occurrences across all keys while preserving other values. */
    @OptIn(InternalAPI::class)
    override suspend fun removeWithValue(v: Value) {
        httpClient.post(
            buildStandardUrl(baseUrl, removeWithValueRoute)
        ) {
            body = v
            bodyType = valueTypeInfo
            contentType(contentType)
        }.throwOnUnsuccess { "Unable to remove $v" }
    }

    /** Posts [k] as the entire body to clear its list in one request. */
    @OptIn(InternalAPI::class)
    override suspend fun clear(k: Key) {
        httpClient.post(
            buildStandardUrl(baseUrl, clearRoute)
        ) {
            body = k
            bodyType = keyTypeInfo
            contentType(contentType)
        }.throwOnUnsuccess { "Unable to clear data with key $k" }
    }

    /** Posts [v] to clear the full list of each matching key, including its other values. */
    @OptIn(InternalAPI::class)
    override suspend fun clearWithValue(v: Value) {
        httpClient.post(
            buildStandardUrl(baseUrl, clearWithValueRoute)
        ) {
            body = v
            bodyType = valueTypeInfo
            contentType(contentType)
        }.throwOnUnsuccess { "Unable to clear data with value $v" }
    }

    /** Posts the replacement lists in one request. An empty list requests removal of its key. */
    @OptIn(InternalAPI::class)
    override suspend fun set(toSet: Map<Key, List<Value>>) {
        httpClient.post(
            buildStandardUrl(baseUrl, setRoute)
        ) {
            body = toSet
            bodyType = keyToValuesMapTypeInfo
            contentType(contentType)
        }.throwOnUnsuccess { "Unable to set data $toSet" }
    }

    /** Provides the standard body types and change subscriptions for the one-to-many writer. */
    companion object {
        /**
         * Derives types for individual keys, values and maps of lists. Each default stream requires
         * the WebSockets plugin and reconnects while collected, waiting one second after failures.
         */
        inline operator fun <reified Key : Any, reified Value : Any> invoke(
            baseUrl: String,
            httpClient: HttpClient,
            contentType: ContentType,
            onNewValue: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onNewValueRoute),
            ),
            onValueRemoved: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onValueRemovedRoute),
            ),
            onDataCleared: Flow<Key> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onDataClearedRoute),
            ),
        ) = KtorWriteKeyValuesRepoClient<Key, Value>(
            baseUrl,
            httpClient,
            contentType,
            onNewValue,
            onValueRemoved,
            onDataCleared,
            typeInfo<Key>(),
            typeInfo<Value>(),
            typeInfo<Map<Key, List<Value>>>()
        )
    }
}
