package dev.inmo.micro_utils.repos.ktor

import com.benasher44.uuid.uuid4
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests
import dev.inmo.micro_utils.repos.ktor.client.crud.KtorCRUDRepoClient
import dev.inmo.micro_utils.repos.ktor.server.crud.configureCRUDRepoRoutes
import io.ktor.client.HttpClient
import io.ktor.client.plugins.logging.Logging
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Exercise real HTTP requests with the local server's change streams already available. */
class KtorCRUDRepoTests : CommonCRUDRepoTests() {
    /** Server storage and the event source for this test instance. */
    private val source = MapCRUDRepo<Registered, String, New>(
        updateCallback = { new, id, _ ->
            Registered(
                id = id,
                data = new.data
            )
        }
    ) {
        val id = uuid4().toString()
        id to Registered(
            id = id,
            data = it.data
        )
    }

    /** The bound port is chosen by the OS to allow independent test processes. */
    private var engine: EmbeddedServer<*, *>? = null

    /** Use the same client for all requests within a test. */
    private val httpClient = KtorRepoTestsHelper.client()

    /** Start the requested routes before constructing the client. */
    @BeforeTest
    fun beforeTest() {
        engine = KtorRepoTestsHelper.beforeTest(port = 0) {
            configureCRUDRepoRoutes(originalRepo = source) {
                it
            }
        }
    }

    /** Tear down both ends of the connection after every test. */
    @AfterTest
    fun afterTest() {
        httpClient.close()
        engine?.let(KtorRepoTestsHelper::afterTest)
    }

    /** WebSocket transport is exercised independently by [KtorRepositoryTransportTests]. */
    override val repoCreator: suspend () -> CRUDRepo<Registered, String, New> = {
        val port = requireNotNull(value = engine).engine.resolvedConnectors().single().port
        KtorCRUDRepoClient<Registered, String, New>(
            baseUrl = "http://127.0.0.1:$port",
            httpClient = httpClient,
            contentType = ContentType.Application.Json,
            newObjectsFlow = source.newObjectsFlow,
            updatedObjectsFlow = source.updatedObjectsFlow,
            deletedObjectsIdsFlow = source.deletedObjectsIdsFlow,
            idSerializer = {
                it
            }
        )
    }

    @Test
    fun testCRUDFunctions() {
        runTest {
            val map = mutableMapOf<Int, ComplexData>()
            val repo = MapCRUDRepo<ComplexData, Int, SimpleData>(
                map,
                { newValue, id, oldValue ->
                    oldValue.copy(title = newValue.title)
                }
            ) {
                size to ComplexData(size, title = it.title)
            }
            val server = io.ktor.server.engine.embeddedServer(
                CIO,
                0,
                "127.0.0.1"
            ) {
                install(ContentNegotiation) {
                    json()
                }
                install(WebSockets) {
                    contentConverter = KotlinxWebsocketSerializationConverter(Json)
                }
                routing {
                    configureCRUDRepoRoutes(
                        repo
                    ) {
                        it.toInt()
                    }
                }
            }.start(false)
            val client = HttpClient {
                install(io.ktor.client.plugins.contentnegotiation.ContentNegotiation) {
                    json()
                }
                install(Logging)
                install(io.ktor.client.plugins.websocket.WebSockets) {
                    contentConverter = KotlinxWebsocketSerializationConverter(Json)
                }
            }
            val crudClient = KtorCRUDRepoClient<ComplexData, Int, SimpleData>(
                "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}",
                client,
                ContentType.Application.Json
            ) {
                it.toString()
            }

            val created = crudClient.create(SimpleData("Example")).single()
            assertEquals(map.size, 1)
            assertEquals(map.size.toLong(), crudClient.count())
            assertEquals(1, crudClient.count())
            assertEquals(map.getValue(map.keys.first()), created)

            val updated = crudClient.update(created.id, SimpleData("Example2"))
            assertEquals(map.size, 1)
            assertEquals(map.size.toLong(), crudClient.count())
            assertEquals(1, crudClient.count())
            assertEquals(map.getValue(map.keys.first()), updated)

            crudClient.deleteById(created.id)
            assertEquals(map.size, 0)
            assertEquals(map.size.toLong(), crudClient.count())
            assertEquals(0, crudClient.count())

            assertEquals(map, crudClient.getAll())

            client.close()
            server.stop()
        }
    }
}
