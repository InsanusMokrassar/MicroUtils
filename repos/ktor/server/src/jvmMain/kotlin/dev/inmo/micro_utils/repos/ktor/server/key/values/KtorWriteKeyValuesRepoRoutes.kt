package dev.inmo.micro_utils.repos.ktor.server.key.values

import dev.inmo.micro_utils.ktor.server.*
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.ktor.common.one_to_many.*
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.util.reflect.typeInfo

/**
 * Accepts maps of lists for append, replacement and removal. Clearing one list takes a key.
 * The two operations that take a value either remove matching occurrences across lists
 * or clear each matching list in full. Each POST replies with HTTP 200 after [originalRepo] returns.
 * Registration captures the key, value and map types that Ktor uses to decode request bodies.
 *
 * Separate WebSocket routes collect the repository's addition, removal and clear streams
 * for each connection, sending pairs for individual changes and keys for cleared lists.
 */
inline fun <reified Key : Any, reified Value : Any> Route.configureWriteKeyValuesRepoRoutes (
    originalRepo: WriteKeyValuesRepo<Key, Value>
) {
    includeWebsocketHandling(
        onNewValueRoute,
        originalRepo.onNewValue
    )

    includeWebsocketHandling(
        onValueRemovedRoute,
        originalRepo.onValueRemoved
    )

    includeWebsocketHandling(
        onDataClearedRoute,
        originalRepo.onDataCleared
    )

    val mapType = typeInfo<Map<Key, List<Value>>>()
    val keyType = typeInfo<Key>()
    val valueType = typeInfo<Value>()

    post(addRoute) {
        originalRepo.add(call.receive(mapType))
        call.respond(HttpStatusCode.OK)
    }

    post(setRoute) {
        originalRepo.set(call.receive(mapType))
        call.respond(HttpStatusCode.OK)
    }

    post(removeRoute) {
        originalRepo.remove(call.receive(mapType))
        call.respond(HttpStatusCode.OK)
    }

    post(removeWithValueRoute) {
        originalRepo.removeWithValue(v = call.receive(typeInfo = valueType))
        call.respond(HttpStatusCode.OK)
    }

    post(clearRoute) {
        originalRepo.clear(k = call.receive(typeInfo = keyType))
        call.respond(HttpStatusCode.OK)
    }

    post(clearWithValueRoute) {
        originalRepo.clearWithValue(v = call.receive(typeInfo = valueType))
        call.respond(HttpStatusCode.OK)
    }
}
