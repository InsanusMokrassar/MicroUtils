package dev.inmo.micro_utils.repos.ktor.server.crud

import dev.inmo.micro_utils.ktor.server.*
import dev.inmo.micro_utils.repos.UpdatedValuePair
import dev.inmo.micro_utils.repos.WriteCRUDRepo
import dev.inmo.micro_utils.repos.ktor.common.crud.*
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.util.reflect.typeInfo

/**
 * Registers batch POST handlers for creation, update and deletion. Creation accepts a list
 * of inputs and update accepts ID and input pairs. Both return the objects from [originalRepo].
 * Deletion accepts a list of IDs and replies with HTTP 200 when the call completes.
 * Registration captures the element types of the request and response lists for Ktor.
 *
 * Each WebSocket connection collects the corresponding creation, update or deletion flow
 * and sends its elements using Ktor's WebSocket serializer.
 */
inline fun <reified ObjectType : Any, reified IdType : Any, reified InputValue : Any> Route.configureWriteCRUDRepoRoutes(
    originalRepo: WriteCRUDRepo<ObjectType, IdType, InputValue>
) {
    includeWebsocketHandling(
        newObjectsFlowRouting,
        originalRepo.newObjectsFlow,
    )
    includeWebsocketHandling(
        updatedObjectsFlowRouting,
        originalRepo.updatedObjectsFlow
    )
    includeWebsocketHandling(
        deletedObjectsIdsFlowRouting,
        originalRepo.deletedObjectsIdsFlow
    )

    val inputListTypeInfo = typeInfo<List<InputValue>>()
    val updateListTypeInfo = typeInfo<List<UpdatedValuePair<IdType, InputValue>>>()
    val idListTypeInfo = typeInfo<List<IdType>>()
    val objectListTypeInfo = typeInfo<List<ObjectType>>()

    post(createRouting) {
        call.respond(
            message = originalRepo.create(values = call.receive(typeInfo = inputListTypeInfo)),
            typeInfo = objectListTypeInfo
        )
    }

    post(updateRouting) {
        call.respond(
            message = originalRepo.update(values = call.receive(typeInfo = updateListTypeInfo)),
            typeInfo = objectListTypeInfo
        )
    }

    post(deleteByIdRouting) {
        originalRepo.deleteById(ids = call.receive(typeInfo = idListTypeInfo))
        call.respond(HttpStatusCode.OK)
    }
}
