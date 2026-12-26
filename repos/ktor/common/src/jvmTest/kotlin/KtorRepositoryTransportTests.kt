package dev.inmo.micro_utils.repos.ktor

import dev.inmo.micro_utils.ktor.client.createStandardWebsocketFlow
import dev.inmo.micro_utils.ktor.server.includeWebsocketHandling
import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.MapReadKeyValuesRepo
import dev.inmo.micro_utils.repos.ReadMapCRUDRepo
import dev.inmo.micro_utils.repos.ktor.client.crud.KtorCRUDRepoClient
import dev.inmo.micro_utils.repos.ktor.client.crud.KtorReadCRUDRepoClient
import dev.inmo.micro_utils.repos.ktor.client.key.value.KtorKeyValueRepoClient
import dev.inmo.micro_utils.repos.ktor.client.key.value.KtorReadKeyValueRepoClient
import dev.inmo.micro_utils.repos.ktor.client.key.values.KtorKeyValuesRepoClient
import dev.inmo.micro_utils.repos.ktor.client.key.values.KtorReadKeyValuesRepoClient
import dev.inmo.micro_utils.repos.ktor.server.crud.configureReadCRUDRepoRoutes
import dev.inmo.micro_utils.repos.ktor.server.key.value.configureKeyValueRepoRoutes
import dev.inmo.micro_utils.repos.ktor.server.key.value.configureReadKeyValueRepoRoutes
import dev.inmo.micro_utils.repos.ktor.server.key.values.configureKeyValuesRepoRoutes
import dev.inmo.micro_utils.repos.ktor.server.key.values.configureReadKeyValuesRepoRoutes
import io.ktor.client.HttpClient
import io.ktor.client.plugins.ServerResponseException
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Exercises repository clients against JSON and WebSocket endpoints on an isolated loopback server. */
class KtorRepositoryTransportTests {
    /** Distinct records for keys that can collide after query parameter decoding. */
    private val records = mapOf(
        "a%2Fb" to "x%2Fy",
        "a/b" to "x/y",
        "a+b" to "x+y",
        "a b" to "x y",
        "a&b" to "x&y"
    )

    /** A single page covering every record in the fixture. */
    private val page = FirstPagePagination(size = records.size)

    /** Emits an event on subscription, avoiding races between opening a socket and publishing a change. */
    private fun Route.events(source: String) {
        includeWebsocketHandling(
            suburl = "onNewValue",
            flow = flowOf(value = "key" to source)
        )
        includeWebsocketHandling(
            suburl = "onValueRemoved",
            flow = flowOf(value = "removed-$source")
        )
        includeWebsocketHandling(
            suburl = "newObjectsFlow",
            flow = flowOf(value = source)
        )
        includeWebsocketHandling(
            suburl = "updatedObjectsFlow",
            flow = flowOf(value = "updated-$source")
        )
        includeWebsocketHandling(
            suburl = "deletedObjectsIdsFlow",
            flow = flowOf(value = "deleted-$source")
        )

        // KVs sends a pair on removal, while KV sends only the key.
        route(path = "/lists") {
            includeWebsocketHandling(
                suburl = "onNewValue",
                flow = flowOf(value = "key" to source)
            )
            includeWebsocketHandling(
                suburl = "onValueRemoved",
                flow = flowOf(value = "key" to "removed-$source")
            )
            includeWebsocketHandling(
                suburl = "onDataCleared",
                flow = flowOf(value = "cleared-$source")
            )
        }
    }

    /** Runs one bounded check and closes both ends of the connection even on assertion failure. */
    private fun withServer(check: suspend HttpClient.(String) -> Unit) = runBlocking {
        val server = KtorRepoTestsHelper.beforeTest(port = 0) {
            val kv = MapKeyValueRepo(map = records.toMutableMap())
            val kvs = MapKeyValuesRepo(
                map = records.mapValues {
                    mutableListOf(it.value)
                }.toMutableMap()
            )

            route(path = "/crud") {
                configureReadCRUDRepoRoutes(
                    originalRepo = ReadMapCRUDRepo(map = records),
                    idsSerializer = String.serializer(),
                    serialFormat = Json
                )
            }
            route(path = "/kv") {
                configureKeyValueRepoRoutes(
                    originalRepo = kv,
                    idsSerializer = String.serializer(),
                    valueSerializer = String.serializer(),
                    serialFormat = Json
                )
            }
            route(path = "/read/kv") {
                configureReadKeyValueRepoRoutes(
                    originalRepo = kv,
                    idsSerializer = String.serializer(),
                    valueSerializer = String.serializer(),
                    serialFormat = Json
                )
            }
            route(path = "/kvs") {
                configureKeyValuesRepoRoutes(
                    originalRepo = kvs,
                    keySerializer = String.serializer(),
                    valueSerializer = String.serializer(),
                    serialFormat = Json
                )
            }
            route(path = "/read/kvs") {
                configureReadKeyValuesRepoRoutes(
                    originalRepo = kvs,
                    keySerializer = String.serializer(),
                    valueSerializer = String.serializer(),
                    serialFormat = Json
                )
            }
            route(path = "/nullable") {
                configureReadKeyValuesRepoRoutes(
                    originalRepo = MapReadKeyValuesRepo(
                        map = mapOf(
                            "a" to listOf(element = "x"),
                            "b" to listOf(element = null)
                        )
                    ),
                    keySerializer = String.serializer(),
                    valueSerializer = String.serializer().nullable,
                    serialFormat = Json
                )
            }
            get(path = "/fail/{operation}") {
                call.respondText(
                    text = "error",
                    status = HttpStatusCode.InternalServerError
                )
            }

            events(source = "root")
            route(path = "/nested") {
                events(source = "nested")
            }
        }

        try {
            val port = server.engine.resolvedConnectors().single().port
            KtorRepoTestsHelper.client().use { client ->
                withTimeout(timeMillis = 5_000) {
                    client.check("http://127.0.0.1:$port")
                }
            }
        } finally {
            server.stop()
        }
    }

    /** Uses the read-only JSON factory so ID type inference is exercised independently of the full CRUD client. */
    private fun HttpClient.crud(url: String) = KtorReadCRUDRepoClient<String, String>(
        baseUrl = url,
        httpClient = this,
        idsSerializer = String.serializer(),
        serialFormat = Json,
        contentType = ContentType.Application.Json
    )

    /** Uses the default change stream of a JSON key-value client. */
    private fun HttpClient.kv(url: String) = KtorKeyValueRepoClient(
        baseUrl = url,
        httpClient = this,
        contentType = ContentType.Application.Json,
        idSerializer = String.serializer(),
        valueSerializer = String.serializer(),
        serialFormat = Json
    )

    /** Both CRUD factories must preserve literal percent escapes, plus signs and query separators in IDs. */
    @Test
    fun R07PreservesJsonCrudIds() = withServer { url ->
        val full = KtorCRUDRepoClient<String, String, String>(
            baseUrl = "$url/crud",
            httpClient = this,
            idsSerializer = String.serializer(),
            serialFormat = Json,
            contentType = ContentType.Application.Json
        )
        val read = crud(url = "$url/crud")

        for ((key, value) in records) {
            assertEquals(
                expected = value,
                actual = full.getById(id = key)
            )
            assertEquals(
                expected = value,
                actual = read.getById(id = key)
            )
        }
    }

    /** Checks the key lookup and value filter on both full and read-only KV routes. */
    @Test
    fun R07PreservesJsonKvKeysAndValues() = withServer { url ->
        val full = kv(url = "$url/kv")
        val read = KtorReadKeyValueRepoClient(
            baseUrl = "$url/read/kv",
            httpClient = this,
            idsSerializer = String.serializer(),
            valueSerializer = String.serializer(),
            serialFormat = Json,
            contentType = ContentType.Application.Json
        )

        for (repo in listOf(
            full,
            read
        )) {
            for ((key, value) in records) {
                assertEquals(
                    expected = value,
                    actual = repo.get(k = key)
                )
                assertEquals(
                    expected = listOf(element = key),
                    actual = repo.keys(
                        v = value,
                        pagination = page
                    ).results
                )
            }
        }
    }

    /** Checks the key lookup and value filter on both full and read-only KVs routes. */
    @Test
    fun R07PreservesJsonKvsKeysAndValues() = withServer { url ->
        val full = KtorKeyValuesRepoClient(
            baseUrl = "$url/kvs",
            httpClient = this,
            contentType = ContentType.Application.Json,
            keySerializer = String.serializer(),
            valueSerializer = String.serializer(),
            serialFormat = Json
        )
        val read = KtorReadKeyValuesRepoClient(
            baseUrl = "$url/read/kvs",
            httpClient = this,
            idsSerializer = String.serializer(),
            valueSerializer = String.serializer(),
            serialFormat = Json,
            contentType = ContentType.Application.Json
        )

        for (repo in listOf(
            full,
            read
        )) {
            for ((key, value) in records) {
                assertEquals(
                    expected = listOf(element = value),
                    actual = repo.get(
                        k = key,
                        pagination = page
                    ).results
                )
                assertEquals(
                    expected = listOf(element = key),
                    actual = repo.keys(
                        v = value,
                        pagination = page
                    ).results
                )
            }
        }
    }

    /** Verifies that an absolute HTTP base URL opens a WebSocket for the default change stream. */
    @Test
    fun R38SubscribesThroughHttpBaseUrl() = withServer { url ->
        assertEquals(
            expected = "key" to "nested",
            actual = kv(url = "$url/nested").onNewValue.first()
        )
    }

    /** R38. Fail before opening a socket and measure the default retry delay in virtual time. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun R38SecureSubscriptionWaitsBeforeRetry() = runTest {
        val attempts = mutableListOf<Pair<URLProtocol, Long>>()
        KtorRepoTestsHelper.client().use { client ->
            launch {
                val subscription = this
                client.createStandardWebsocketFlow<String>(url = "https://127.0.0.1/events") {
                    attempts.add(element = url.protocol to testScheduler.currentTime)
                    if (attempts.size == 2) subscription.cancel()
                    error("Simulated connection failure")
                }.collect()
            }.join()
        }

        assertEquals(
            expected = listOf(
                URLProtocol.WSS to 0L,
                URLProtocol.WSS to 1_000L
            ),
            actual = attempts
        )
    }

    /** Verifies that both ID pages and maps preserve the concrete ID serializer. */
    @Test
    fun R39DecodesReadOnlyCrudIdsAndMap() = withServer { url ->
        val repo = crud(url = "$url/crud")

        assertEquals(
            expected = records.keys.toList(),
            actual = repo.getIdsByPagination(pagination = page).results
        )
        assertEquals(
            expected = records,
            actual = repo.getAll()
        )
    }

    /** A text error body must fail both reads even when the HTTP client leaves status validation to callers. */
    @Test
    fun R40RejectsHttpErrorBodies() = withServer { url ->
        assertFailsWith<ServerResponseException> {
            kv(url = "$url/fail").get(k = "key")
        }
        assertFailsWith<ServerResponseException> {
            crud(url = "$url/fail").getById(id = "key")
        }

        assertNull(actual = kv(url = "$url/kv").get(k = "missing"))
        assertNull(actual = crud(url = "$url/crud").getById(id = "missing"))
    }

    /** Explicit null selects the value-filtered overload while an absent parameter leaves the query unfiltered. */
    @Test
    fun R41DistinguishesNullFromMissingValue() = withServer { url ->
        val repo = KtorReadKeyValuesRepoClient(
            baseUrl = "$url/nullable",
            httpClient = this,
            idsSerializer = String.serializer(),
            valueSerializer = String.serializer().nullable,
            serialFormat = Json,
            contentType = ContentType.Application.Json
        )

        assertTrue(actual = repo.contains(k = "a"))
        assertFalse(
            actual = repo.contains(
                k = "a",
                v = null
            )
        )
        assertTrue(
            actual = repo.contains(
                k = "b",
                v = null
            )
        )
        assertEquals(
            expected = listOf(
                "a",
                "b"
            ),
            actual = repo.keys(pagination = page).results
        )
        assertEquals(
            expected = listOf(element = "b"),
            actual = repo.keys(
                v = null,
                pagination = page
            ).results
        )
    }

    /** Each factory receiving a subpart must subscribe to the nested stream even when root routes exist. */
    @Test
    fun R44SubscribesToRepositorySubpart() = withServer { url ->
        val base = "ws://" + url.removePrefix(prefix = "http://")
        val crud = KtorCRUDRepoClient<String, String, String>(
            baseUrl = base,
            subpart = "nested",
            httpClient = this,
            contentType = ContentType.Application.Json,
            idSerializer = {
                it
            }
        )
        val kv = KtorKeyValueRepoClient<String, String>(
            baseUrl = base,
            subpart = "nested",
            httpClient = this,
            contentType = ContentType.Application.Json,
            idSerializer = {
                it
            },
            valueSerializer = {
                it
            }
        )
        val kvs = KtorKeyValuesRepoClient<String, String>(
            baseUrl = base,
            subpart = "nested/lists",
            httpClient = this,
            contentType = ContentType.Application.Json,
            keySerializer = {
                it
            },
            valueSerializer = {
                it
            }
        )

        assertEquals(
            expected = listOf(
                "nested",
                "updated-nested",
                "deleted-nested"
            ),
            actual = listOf(
                crud.newObjectsFlow.first(),
                crud.updatedObjectsFlow.first(),
                crud.deletedObjectsIdsFlow.first()
            )
        )
        assertEquals(
            expected = "key" to "nested",
            actual = kv.onNewValue.first()
        )
        assertEquals(
            expected = "removed-nested",
            actual = kv.onValueRemoved.first()
        )
        assertEquals(
            expected = "key" to "nested",
            actual = kvs.onNewValue.first()
        )
        assertEquals(
            expected = "key" to "removed-nested",
            actual = kvs.onValueRemoved.first()
        )
        assertEquals(
            expected = "cleared-nested",
            actual = kvs.onDataCleared.first()
        )
    }
}
