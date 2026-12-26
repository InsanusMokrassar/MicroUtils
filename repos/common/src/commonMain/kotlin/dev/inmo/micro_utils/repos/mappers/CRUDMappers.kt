package dev.inmo.micro_utils.repos.mappers

import dev.inmo.micro_utils.common.*
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Translates IDs before querying [to] and maps the returned objects and IDs back through
 * [mapper]. The delegate chooses page boundaries and order. Conversions never reorder a page.
 *
 * @param to Source of stored objects and IDs.
 * @param mapper Converts the exposed IDs and objects to and from the source representation.
 */
open class MapperReadCRUDRepo<FromId, FromRegistered, ToId, ToRegistered>(
    private val to: ReadCRUDRepo<ToRegistered, ToId>,
    mapper: MapperRepo<FromId, FromRegistered, ToId, ToRegistered>
) : ReadCRUDRepo<FromRegistered, FromId>, MapperRepo<FromId, FromRegistered, ToId, ToRegistered> by mapper {
    /** Converts each object on the requested page, retaining its number, size and total. */
    override suspend fun getByPagination(
        pagination: Pagination
    ): PaginationResult<FromRegistered> = to.getByPagination(
        pagination
    ).let {
        it.changeResultsUnchecked(
            it.results.map { it.toInnerValue() }
        )
    }

    /** Converts the IDs in the delegate's order, preserving the page number, size and total. */
    override suspend fun getIdsByPagination(pagination: Pagination): PaginationResult<FromId> = to.getIdsByPagination(
        pagination
    ).let {
        it.changeResultsUnchecked(
            it.results.map { it.toInnerKey() }
        )
    }

    /** Uses the delegate's object count without fetching or converting any objects. */
    override suspend fun count(): Long = to.count()

    /** Converts [id] before testing membership in the delegate. */
    override suspend fun contains(id: FromId): Boolean = to.contains(id.toOutKey())

    /** Converts both sides of every entry. Distinct stored IDs must map to distinct exposed IDs. */
    override suspend fun getAll(): Map<FromId, FromRegistered> = to.getAll().asSequence().associate { (k, v) ->
        k.toInnerKey() to v.toInnerValue()
    }

    /** Looks up the converted [id] and converts the object only when the lookup succeeds. */
    override suspend fun getById(id: FromId): FromRegistered? = to.getById(
        id.toOutKey()
    ) ?.toInnerValue()
}

/**
 * Wraps this [ReadCRUDRepo] with a mapper to expose different key and value types.
 *
 * @param FromKey The desired external ID type
 * @param FromValue The desired external object type
 * @param ToKey The current internal ID type
 * @param ToValue The current internal object type
 * @param mapper The mapper defining the type conversions
 * @return A mapped repository with the new type system
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <FromKey, FromValue, ToKey, ToValue> ReadCRUDRepo<ToValue, ToKey>.withMapper(
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
): ReadCRUDRepo<FromValue, FromKey> = MapperReadCRUDRepo(this, mapper)

/**
 * Wraps this [ReadCRUDRepo] with custom conversion functions for keys and values.
 *
 * @param FromKey The desired external ID type
 * @param FromValue The desired external object type
 * @param ToKey The current internal ID type
 * @param ToValue The current internal object type
 * @param keyFromToTo Converts external keys to internal keys
 * @param valueFromToTo Converts external values to internal values
 * @param keyToToFrom Converts internal keys to external keys
 * @param valueToToFrom Converts internal values to external values
 * @return A mapped repository with the new type system
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <reified FromKey, reified FromValue, reified ToKey, reified ToValue> ReadCRUDRepo<ToValue, ToKey>.withMapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
): ReadCRUDRepo<FromValue, FromKey> = withMapper(
    mapper(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom)
)

/**
 * Converts IDs and inputs before submitting each batch to [to]. Registered objects use
 * a separate conversion for returned results and for events collected from the delegate.
 * If a result conversion fails, the write may already have succeeded.
 *
 * @param to Destination for all mutations and source of change notifications.
 * @param mapper Converts IDs and registered objects between the exposed and stored types.
 * @param inputMapper Converts creation and update inputs to the delegate's input type.
 */
open class MapperWriteCRUDRepo<FromId, FromRegistered, FromInput, ToId, ToRegistered, ToInput>(
    private val to: WriteCRUDRepo<ToRegistered, ToId, ToInput>,
    mapper: MapperRepo<FromId, FromRegistered, ToId, ToRegistered>,
    inputMapper: SimpleSuspendableMapper<FromInput, ToInput>
) : WriteCRUDRepo<FromRegistered, FromId, FromInput>,
    MapperRepo<FromId, FromRegistered, ToId, ToRegistered> by mapper,
    SimpleSuspendableMapper<FromInput, ToInput> by inputMapper {
    /** Converts newly registered objects as the delegate emits them. */
    override val newObjectsFlow: Flow<FromRegistered> = to.newObjectsFlow.map { it.toInnerValue() }
    /** Maps the delegate's update events, preserving its grouping of repeated IDs. */
    override val updatedObjectsFlow: Flow<FromRegistered> = to.updatedObjectsFlow.map { it.toInnerValue() }
    /** Converts each deleted ID to the caller's representation. */
    override val deletedObjectsIdsFlow: Flow<FromId> = to.deletedObjectsIdsFlow.map { it.toInnerKey() }

    /** Converts all requested IDs before making one deletion request. */
    override suspend fun deleteById(ids: List<FromId>) = to.deleteById(ids.map { it.toOutKey() })

    /** Converts each ID and input in order and maps the final objects returned by the batch. */
    override suspend fun update(
        values: List<UpdatedValuePair<FromId, FromInput>>
    ): List<FromRegistered> = to.update(
        values.map {
            it.first.toOutKey() to convert(it.second)
        }
    ).map { it.toInnerValue() }

    /** Converts [id] and [value] independently and preserves a missing result as `null`. */
    override suspend fun update(
        id: FromId,
        value: FromInput
    ): FromRegistered? = to.update(id.toOutKey(), convert(value)) ?.toInnerValue()

    /** Converts all inputs before creating objects, then maps each returned registered object. */
    override suspend fun create(values: List<FromInput>): List<FromRegistered> = to.create(
        values.map {
            convert(it)
        }
    ).map {
        it.toInnerValue()
    }

}

/**
 * Adapts writes and notifications with [mapper], using [simpleSuspendableMapper] for input
 * values supplied to create and update operations.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <FromKey, FromValue, FromInput, ToKey, ToValue, ToInput> WriteCRUDRepo<ToValue, ToKey, ToInput>.withMapper(
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>,
    simpleSuspendableMapper: SimpleSuspendableMapper<FromInput, ToInput>
): WriteCRUDRepo<FromValue, FromKey, FromInput> = MapperWriteCRUDRepo(this, mapper, simpleSuspendableMapper)

/**
 * Builds a [MapperWriteCRUDRepo] from ID, object and input conversions. Omitted functions
 * cast between the corresponding exposed and delegate types.
 *
 * @param keyFromToTo Converts a caller's ID to a stored ID.
 * @param valueFromToTo Converts an exposed object to its stored representation.
 * @param inputFromToTo Converts creation and update inputs to the delegate's input type.
 * @param keyToToFrom Restores the exposed ID from a stored ID.
 * @param valueToToFrom Converts stored objects for results and notifications.
 * @param inputToToFrom Supplies the reverse conversion for the input mapper.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <reified FromKey, reified FromValue, reified FromInput, reified ToKey, reified ToValue, reified ToInput> WriteCRUDRepo<ToValue, ToKey, ToInput>.withMapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline inputFromToTo: suspend FromInput.() -> ToInput = { this as ToInput },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
    noinline inputToToFrom: suspend ToInput.() -> FromInput = { this as FromInput },
): WriteCRUDRepo<FromValue, FromKey, FromInput> = withMapper(
    mapper(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom),
    simpleSuspendableMapper({ inputToToFrom(it) }, { inputFromToTo(it) })
)

/**
 * Combines [MapperReadCRUDRepo] and [MapperWriteCRUDRepo] over one [CRUDRepo]. Both use
 * the same ID and object conversions, so reads and notifications expose the same types.
 *
 * @param to Underlying repository that stores the objects.
 * @param mapper Converts IDs and registered objects in both directions.
 * @param inputMapper Converts creation and update inputs independently of registered objects.
 */
@Suppress("DELEGATED_MEMBER_HIDES_SUPERTYPE_OVERRIDE")
open class MapperCRUDRepo<FromId, FromRegistered, FromInput, ToId, ToRegistered, ToInput>(
    private val to: CRUDRepo<ToRegistered, ToId, ToInput>,
    private val mapper: MapperRepo<FromId, FromRegistered, ToId, ToRegistered>,
    private val inputMapper: SimpleSuspendableMapper<FromInput, ToInput>
) : CRUDRepo<FromRegistered, FromId, FromInput>,
    MapperRepo<FromId, FromRegistered, ToId, ToRegistered> by mapper,
    ReadCRUDRepo<FromRegistered, FromId> by MapperReadCRUDRepo(to, mapper),
    WriteCRUDRepo<FromRegistered, FromId, FromInput> by MapperWriteCRUDRepo(to, mapper, inputMapper)


/**
 * Exposes a [MapperCRUDRepo] using [mapper] for IDs and registered objects and
 * [simpleSuspendableMapper] for creation and update inputs.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <FromKey, FromValue, FromInput, ToKey, ToValue, ToInput> CRUDRepo<ToValue, ToKey, ToInput>.withMapper(
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>,
    simpleSuspendableMapper: SimpleSuspendableMapper<FromInput, ToInput>
): CRUDRepo<FromValue, FromKey, FromInput> = MapperCRUDRepo(this, mapper, simpleSuspendableMapper)

/**
 * Wraps reads, writes and change flows with a shared set of conversions. Supply functions
 * for incompatible ID, registered object and input types. Omitted functions use casts.
 *
 * @param keyFromToTo Converts a caller's ID to a stored ID.
 * @param valueFromToTo Converts an exposed object to its stored representation.
 * @param inputFromToTo Converts creation and update inputs to the delegate's input type.
 * @param keyToToFrom Restores the exposed ID from a stored ID.
 * @param valueToToFrom Converts stored objects for results and notifications.
 * @param inputToToFrom Supplies the reverse conversion for the input mapper.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <reified FromKey, reified FromValue, reified FromInput, reified ToKey, reified ToValue, reified ToInput> CRUDRepo<ToValue, ToKey, ToInput>.withMapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline inputFromToTo: suspend FromInput.() -> ToInput = { this as ToInput },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
    noinline inputToToFrom: suspend ToInput.() -> FromInput = { this as FromInput },
): CRUDRepo<FromValue, FromKey, FromInput> = withMapper(
    mapper(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom),
    simpleSuspendableMapper({ inputToToFrom(it) }, { inputFromToTo(it) })
)
