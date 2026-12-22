package dev.inmo.micro_utils.repos.ktor

import io.ktor.client.*
import io.ktor.client.plugins.logging.*
import io.ktor.serialization.kotlinx.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import kotlinx.serialization.json.Json

object KtorRepoTestsHelper {
    /** Starts a loopback server with JSON and WebSockets. Pass zero for an OS-assigned [port]. */
    fun beforeTest(
        port: Int = 23456,
        routingConfigurator: Routing.() -> Unit
    ): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
        return embeddedServer(
            factory = CIO,
            port = port,
            host = "127.0.0.1"
        ) {
            install(ContentNegotiation) {
                json()
            }
            install(WebSockets) {
                contentConverter = KotlinxWebsocketSerializationConverter(Json)
            }
            routing(routingConfigurator)
        }.start(false)
    }
    fun afterTest(engine: EmbeddedServer<*, *>) {
        engine.stop()
    }
    fun client(): HttpClient = HttpClient {
        install(io.ktor.client.plugins.contentnegotiation.ContentNegotiation) {
            json()
        }
        install(Logging)
        install(io.ktor.client.plugins.websocket.WebSockets) {
            contentConverter = KotlinxWebsocketSerializationConverter(Json)
        }
    }

}
