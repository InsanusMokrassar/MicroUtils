package dev.inmo.micro_utils.repos.ktor

import dev.inmo.micro_utils.pagination.firstPageWithOneElementPagination
import dev.inmo.micro_utils.pagination.utils.getAllWithNextPaging
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValueRepoTests
import dev.inmo.micro_utils.repos.ktor.client.key.value.KtorKeyValueRepoClient
import dev.inmo.micro_utils.repos.ktor.client.key.values.KtorKeyValuesRepoClient
import dev.inmo.micro_utils.repos.ktor.server.key.value.configureKeyValueRepoRoutes
import dev.inmo.micro_utils.repos.ktor.server.key.values.configureKeyValuesRepoRoutes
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.test.*

/** Exercise real HTTP requests with the local server's change streams already available. */
class KtorKeyValueRepoTests : CommonKeyValueRepoTests() {
    /** Server storage and the event source for this test instance. */
    private val source = MapKeyValueRepo<String, String>()

    /** The bound port is chosen by the OS to allow independent test processes. */
    private var engine: EmbeddedServer<*, *>? = null

    /** Use the same client for all requests within a test. */
    private val httpClient = KtorRepoTestsHelper.client()

    /** Start the requested routes before constructing the client. */
    @BeforeTest
    fun beforeTest() {
        engine = KtorRepoTestsHelper.beforeTest(port = 0) {
            configureKeyValueRepoRoutes(
                originalRepo = source,
                idsSerializer = String.serializer(),
                valueSerializer = String.serializer(),
                serialFormat = Json
            )
        }
    }

    /** Tear down both ends of the connection after every test. */
    @AfterTest
    fun afterTest() {
        httpClient.close()
        engine?.let(KtorRepoTestsHelper::afterTest)
    }

    /** WebSocket transport is exercised independently by [KtorRepositoryTransportTests]. */
    override val repoCreator: suspend () -> KeyValueRepo<String, String> = {
        val port = requireNotNull(value = engine).engine.resolvedConnectors().single().port
        KtorKeyValueRepoClient<String, String>(
            baseUrl = "http://127.0.0.1:$port",
            httpClient = httpClient,
            contentType = ContentType.Application.Json,
            idSerializer = KtorRepoTestsHelper::encodeString,
            onNewValue = source.onNewValue,
            onValueRemoved = source.onValueRemoved,
            valueSerializer = KtorRepoTestsHelper::encodeString
        )
    }

    @Test
    fun testKVFunctions() {
        runTest {
            val map = mutableMapOf<Int, ComplexData>()
            val repo = MapKeyValueRepo<Int, ComplexData>(map)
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
                    configureKeyValueRepoRoutes(
                        repo,
                        Int.serializer(),
                        ComplexData.serializer(),
                        Json
                    )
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
            val crudClient = KtorKeyValueRepoClient<Int, ComplexData>(
                "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}",
                client,
                ContentType.Application.Json,
                Int.serializer(),
                ComplexData.serializer(),
                Json
            )

            val dataInOneKey = ComplexData(1, title = "Example1")
            val dataInMultipleKeys = ComplexData(2, title = "Example2")
            val repeatCount = 3

            val dataList = listOf(
                1 to dataInOneKey
            ) + (0 until repeatCount).map {
                (it + 2) to dataInMultipleKeys
            }

            dataList.forEachIndexed { i, (id, data) ->
                crudClient.set(id, data)
                assertEquals(map.size, i + 1)
                assertEquals(map.size.toLong(), crudClient.count())
                assertEquals(i + 1L, crudClient.count())
                dataList.take(i + 1).forEach { (id, data) ->
                    assertEquals(data, map[id])
                    assertEquals(data, crudClient.get(id))
                    assertEquals(map[id], crudClient.get(id))
                }
            }

            dataList.forEach { (id, data) ->
                assertTrue(crudClient.contains(id))
                assertEquals(data, crudClient.get(id))
            }

            assertEquals(
                dataList.mapNotNull { if (it.second == dataInMultipleKeys) it.first else null },
                getAllWithNextPaging(firstPageWithOneElementPagination) {
                    crudClient.keys(dataInMultipleKeys, it)
                }
            )

            assertEquals(
                dataList.mapNotNull { if (it.second == dataInOneKey) it.first else null },
                getAllWithNextPaging(firstPageWithOneElementPagination) {
                    crudClient.keys(dataInOneKey, it)
                }
            )

            assertEquals(
                dataList.map { it.first },
                getAllWithNextPaging(firstPageWithOneElementPagination) {
                    crudClient.keys(it)
                }
            )

            assertEquals(
                dataList.map { it.second },
                getAllWithNextPaging(firstPageWithOneElementPagination) {
                    crudClient.values(it)
                }
            )

            assertEquals(dataList.size.toLong(), crudClient.count())

            crudClient.unsetWithValues(dataInMultipleKeys)
            assertEquals(
                dataList.filter { it.second == dataInOneKey }.size.toLong(),
                crudClient.count()
            )

            crudClient.unset(dataList.first { it.second == dataInOneKey }.first)
            assertEquals(
                0,
                crudClient.count()
            )

            assertEquals(map, crudClient.getAll())

            client.close()
            server.stop()
        }
    }
}
