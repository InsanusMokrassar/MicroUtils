package dev.inmo.micro_utils.repos.ktor.client.crud

import dev.inmo.micro_utils.ktor.client.*
import dev.inmo.micro_utils.ktor.common.*
import dev.inmo.micro_utils.repos.UpdatedValuePair
import dev.inmo.micro_utils.repos.WriteCRUDRepo
import dev.inmo.micro_utils.repos.ktor.common.crud.*
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.util.reflect.typeInfo
import kotlinx.coroutines.flow.Flow

/**
 * Sends each mutation as one POST request. Request builders and response readers define
 * the wire format. The supplied streams deliver events independently of the HTTP results.
 *
 * @param baseUrl Root of the CRUD routes, without a trailing slash.
 * @param httpClient Client used for all write requests.
 * @param newObjectsFlow Source of created objects.
 * @param updatedObjectsFlow Source of stored replacements.
 * @param deletedObjectsIdsFlow Source of removed IDs.
 * @param createSetup Configures a request for a list of new inputs.
 * @param updateSetup Configures a request for ordered ID and input pairs.
 * @param deleteByIdSetup Configures a request for a list of IDs.
 * @param createBodyGetter Extracts the created objects from a response.
 * @param updateBodyGetter Extracts the successful replacements from a response.
 */
class KtorWriteCrudRepoClient<ObjectType, IdType, InputValue> (
    private val baseUrl: String,
    private val httpClient: HttpClient,
    /** Creation events from the configured source, which may include writes by other clients. */
    override val newObjectsFlow: Flow<ObjectType>,
    /** Update events from the configured source, independent of calls to [update]. */
    override val updatedObjectsFlow: Flow<ObjectType>,
    /** Deleted IDs from the configured source. A successful deletion response carries no ID list. */
    override val deletedObjectsIdsFlow: Flow<IdType>,
    private val createSetup: suspend HttpRequestBuilder.(List<InputValue>) -> Unit,
    private val updateSetup: suspend HttpRequestBuilder.(List<UpdatedValuePair<IdType, InputValue>>) -> Unit,
    private val deleteByIdSetup: suspend HttpRequestBuilder.(List<IdType>) -> Unit,
    private val createBodyGetter: suspend HttpResponse.() -> List<ObjectType>,
    private val updateBodyGetter: suspend HttpResponse.() -> List<ObjectType>
) : WriteCRUDRepo<ObjectType, IdType, InputValue> {
    /** Posts [values] using [createSetup] and returns the objects decoded by [createBodyGetter]. */
    override suspend fun create(values: List<InputValue>): List<ObjectType> = httpClient.post(
        buildStandardUrl(baseUrl, createRouting)
    ) {
        createSetup(values)
    }.createBodyGetter()

    /** Sends all ID and input pairs together and returns the server's update results in response order. */
    override suspend fun update(
        values: List<UpdatedValuePair<IdType, InputValue>>
    ): List<ObjectType> = httpClient.post(
        buildStandardUrl(baseUrl, updateRouting)
    ) {
        updateSetup(values)
    }.updateBodyGetter()

    /**
     * Sends [id] and [value] as a single pair to the batch endpoint.
     *
     * @return The first updated object, or `null` for an empty response list.
     */
    override suspend fun update(id: IdType, value: InputValue): ObjectType? = update(listOf(id to value)).firstOrNull()

    /** Posts [ids] using [deleteByIdSetup] and rejects any non-2xx response. */
    override suspend fun deleteById(ids: List<IdType>) {
        httpClient.post(
            buildStandardUrl(baseUrl, deleteByIdRouting)
        ) {
            deleteByIdSetup(ids)
        }.throwOnUnsuccess { "Unable to delete $ids" }
    }

    /** Provides the standard Ktor body conversion and WebSocket defaults for the CRUD writer. */
    companion object {
        /**
         * Captures the request types for lists of inputs, update pairs and IDs sent with [contentType].
         * Creation and update responses both use the stored object list type.
         * Each default stream requires the WebSockets plugin and reconnects while collected,
         * waiting one second after a failed connection or read.
         */
        inline operator fun <reified ObjectType, reified IdType, reified InputValue> invoke(
            baseUrl: String,
            httpClient: HttpClient,
            contentType: ContentType,
            newObjectsFlow: Flow<ObjectType> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, newObjectsFlowRouting),
            ),
            updatedObjectsFlow: Flow<ObjectType> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, updatedObjectsFlowRouting),
            ),
            deletedObjectsIdsFlow: Flow<IdType> = httpClient.createStandardWebsocketFlow(
                buildStandardUrl(baseUrl, deletedObjectsIdsFlowRouting),
            ),
        ): KtorWriteCrudRepoClient<ObjectType, IdType, InputValue> {
            val inputListTypeInfo = typeInfo<List<InputValue>>()
            val updateListTypeInfo = typeInfo<List<UpdatedValuePair<IdType, InputValue>>>()
            val idListTypeInfo = typeInfo<List<IdType>>()
            val objectListTypeInfo = typeInfo<List<ObjectType>>()

            return KtorWriteCrudRepoClient(
                baseUrl = baseUrl,
                httpClient = httpClient,
                newObjectsFlow = newObjectsFlow,
                updatedObjectsFlow = updatedObjectsFlow,
                deletedObjectsIdsFlow = deletedObjectsIdsFlow,
                createSetup = {
                    contentType(type = contentType)
                    setBody(
                        body = it,
                        bodyType = inputListTypeInfo
                    )
                },
                updateSetup = {
                    contentType(type = contentType)
                    setBody(
                        body = it,
                        bodyType = updateListTypeInfo
                    )
                },
                deleteByIdSetup = {
                    contentType(type = contentType)
                    setBody(
                        body = it,
                        bodyType = idListTypeInfo
                    )
                },
                createBodyGetter = {
                    body(typeInfo = objectListTypeInfo)
                },
                updateBodyGetter = {
                    body(typeInfo = objectListTypeInfo)
                }
            )
        }
    }
}
