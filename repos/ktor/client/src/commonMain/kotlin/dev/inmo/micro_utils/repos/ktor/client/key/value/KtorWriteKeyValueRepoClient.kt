package dev.inmo.micro_utils.repos.ktor.client.key.value

import dev.inmo.micro_utils.ktor.client.createStandardWebsocketFlow
import dev.inmo.micro_utils.ktor.client.throwOnUnsuccess
import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.WriteKeyValueRepo
import dev.inmo.micro_utils.repos.ktor.common.key_value.*
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.http.*
import io.ktor.utils.io.InternalAPI
import io.ktor.util.reflect.TypeInfo
import io.ktor.util.reflect.typeInfo
import kotlinx.coroutines.flow.Flow

/**
 * Posts each batch to a dedicated route with its concrete body type and requires a 2xx response.
 * The client forwards the supplied event streams independently of HTTP acknowledgements.
 *
 * @param baseUrl Root of the key-value routes, without a trailing slash.
 * @param httpClient Client configured to serialize request bodies.
 * @param contentType Content type of the posted maps and lists.
 * @param onNewValue Source of stored key-value pairs.
 * @param onValueRemoved Source of removed keys.
 * @param idsListTypeInfo Body type for deletion by key.
 * @param objectsListTypeInfo Body type for deletion by value.
 * @param idsToObjectsMapTypeInfo Body type for batch assignments.
 */
class KtorWriteKeyValueRepoClient<Key, Value>(
    private val baseUrl: String,
    private val httpClient: HttpClient,
    private val contentType: ContentType,
    /** Assignments from the configured source, which can include writes by other clients. */
    override val onNewValue: Flow<Pair<Key, Value>>,
    /** Keys reported as deleted by the event source for both removal operations. */
    override val onValueRemoved: Flow<Key>,
    private val idsListTypeInfo: TypeInfo,
    private val objectsListTypeInfo: TypeInfo,
    private val idsToObjectsMapTypeInfo: TypeInfo
) : WriteKeyValueRepo<Key, Value> {
    /** Posts a list of values for the repository to match against its current entries. */
    @OptIn(InternalAPI::class)
    override suspend fun unsetWithValues(toUnset: List<Value>) {
        httpClient.post(
            buildStandardUrl(baseUrl, unsetWithValuesRoute)
        ) {
            body = toUnset
            bodyType = objectsListTypeInfo
            contentType(contentType)
        }.throwOnUnsuccess { "Unable to unset data with values $toUnset" }
    }

    /** Posts a list of keys for deletion in one request, without first checking their presence. */
    @OptIn(InternalAPI::class)
    override suspend fun unset(toUnset: List<Key>) {
        httpClient.post(
            buildStandardUrl(baseUrl, unsetRoute)
        ) {
            body = toUnset
            bodyType = idsListTypeInfo
            contentType(contentType)
        }.throwOnUnsuccess { "Unable to unset $toUnset" }
    }

    /** Sends the whole assignment map to the server as one typed request body. */
    @OptIn(InternalAPI::class)
    override suspend fun set(toSet: Map<Key, Value>) {
        httpClient.post(
            buildStandardUrl(baseUrl, setRoute)
        ) {
            body = toSet
            bodyType = idsToObjectsMapTypeInfo
            contentType(contentType)
        }.throwOnUnsuccess { "Unable to set $toSet" }
    }

    /** Provides the standard body types and event subscriptions for the key-value writer. */
    companion object {
        /**
         * Derives map and list body types from [Key] and [Value]. Each default event flow requires
         * the WebSockets plugin and reconnects while collected, waiting one second after failures.
         */
        inline operator fun <reified Key, reified Value> invoke(
            baseUrl: String,
            httpClient: HttpClient,
            contentType: ContentType,
            onNewValue: Flow<Pair<Key, Value>> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onNewValueRoute),
            ),
            onValueRemoved: Flow<Key> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, onValueRemovedRoute),
            ),
        ) = KtorWriteKeyValueRepoClient<Key, Value>(
            baseUrl,
            httpClient,
            contentType,
            onNewValue,
            onValueRemoved,
            typeInfo<List<Key>>(),
            typeInfo<List<Value>>(),
            typeInfo<Map<Key, Value>>()
        )
    }
}
