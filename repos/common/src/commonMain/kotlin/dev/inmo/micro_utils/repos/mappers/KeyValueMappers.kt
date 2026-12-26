package dev.inmo.micro_utils.repos.mappers

import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Converts keys and value filters before calling [to]. The delegate orders and pages the
 * entries, then [mapper] converts the results without changing the page boundaries.
 *
 * @param to Source of the stored keys and values.
 * @param mapper Converts exposed keys and values to and from the stored representations.
 */
open class MapperReadKeyValueRepo<FromKey, FromValue, ToKey, ToValue>(
    private val to: ReadKeyValueRepo<ToKey, ToValue>,
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
) : ReadKeyValueRepo<FromKey, FromValue>, MapperRepo<FromKey, FromValue, ToKey, ToValue> by mapper {
    /** Converts [k] before lookup. A null result passes through without invoking the value mapper. */
    override suspend fun get(k: FromKey): FromValue? = to.get(
        k.toOutKey()
    ) ?.toInnerValue()

    /** Converts the values on the delegate's page while preserving order and totals. */
    override suspend fun values(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<FromValue> = to.values(
        pagination,
        reversed
    ).let {
        it.changeResultsUnchecked(
            it.results.map { it.toInnerValue() }
        )
    }

    /** Maps keys after the delegate applies [reversed] and [pagination]. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<FromKey> = to.keys(
        pagination,
        reversed
    ).let {
        it.changeResultsUnchecked(
            it.results.map { it.toInnerKey() }
        )
    }

    /** Converts [v] before the delegate filters and pages matching keys, then maps the keys back. */
    override suspend fun keys(
        v: FromValue,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<FromKey> = to.keys(
        v.toOutValue(),
        pagination,
        reversed
    ).let {
        it.changeResultsUnchecked(
            it.results.map { it.toInnerKey() }
        )
    }

    /** Tests membership using the converted [key], without reading its value. */
    override suspend fun contains(key: FromKey): Boolean = to.contains(
        key.toOutKey()
    )

    /** Converts both sides of each entry. If converted keys collide, the last entry wins. */
    override suspend fun getAll(): Map<FromKey, FromValue> = to.getAll().map { (k, v) ->
        k.toInnerKey() to v.toInnerValue()
    }.toMap()

    /** Uses the delegate's entry count without converting its contents. */
    override suspend fun count(): Long = to.count()
}

/** Exposes [MapperReadKeyValueRepo] with [mapper] handling keys and values for every query. */
@Suppress("NOTHING_TO_INLINE")
inline fun <FromKey, FromValue, ToKey, ToValue> ReadKeyValueRepo<ToKey, ToValue>.withMapper(
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
): ReadKeyValueRepo<FromKey, FromValue> = MapperReadKeyValueRepo(this, mapper)

/**
 * Creates a [MapperReadKeyValueRepo] from conversion functions. Keys and value filters use
 * the forward conversions. Results use the reverse conversions. Omitted functions use casts.
 *
 * @param keyFromToTo Converts a caller's key to a stored key.
 * @param valueFromToTo Converts a caller's value to its stored representation.
 * @param keyToToFrom Restores a caller's key from a stored key.
 * @param valueToToFrom Restores a caller's value from its stored representation.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <reified FromKey, reified FromValue, reified ToKey, reified ToValue> ReadKeyValueRepo<ToKey, ToValue>.withMapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
): ReadKeyValueRepo<FromKey, FromValue> = withMapper(
    mapper(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom)
)

/**
 * Builds each write request in the types accepted by [to]. Change flows convert keys and
 * values in the opposite direction when collected. A failed event conversion can terminate
 * collection after the delegate has applied the change.
 *
 * @param to Destination for writes and source of change notifications.
 * @param mapper Converts exposed keys and values to and from the stored representations.
 */
open class MapperWriteKeyValueRepo<FromKey, FromValue, ToKey, ToValue>(
    private val to: WriteKeyValueRepo<ToKey, ToValue>,
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
) : WriteKeyValueRepo<FromKey, FromValue>, MapperRepo<FromKey, FromValue, ToKey, ToValue> by mapper {
    /** Maps both the key and the assigned value in each event from the delegate. */
    override val onNewValue: Flow<Pair<FromKey, FromValue>> = to.onNewValue.map { (k, v) ->
        k.toInnerKey() to v.toInnerValue()
    }
    /** Converts the deleted key from the delegate's representation. */
    override val onValueRemoved: Flow<FromKey> = to.onValueRemoved.map { k ->
        k.toInnerKey()
    }

    /** Converts entries to one map before writing. A key collision keeps only the last assignment. */
    override suspend fun set(toSet: Map<FromKey, FromValue>) = to.set(
        toSet.map { (k, v) ->
            k.toOutKey() to v.toOutValue()
        }.toMap()
    )

    /** Converts the requested keys and sends them to the delegate in one batch. */
    override suspend fun unset(toUnset: List<FromKey>) = to.unset(
        toUnset.map { k ->
            k.toOutKey()
        }
    )

    /** Converts the value filters and lets the delegate find and remove matching keys. */
    override suspend fun unsetWithValues(toUnset: List<FromValue>) = to.unsetWithValues(
        toUnset.map { it.toOutValue() }
    )
}

/** Adapts writes and change notifications through [mapper] using [MapperWriteKeyValueRepo]. */
@Suppress("NOTHING_TO_INLINE")
inline fun <FromKey, FromValue, ToKey, ToValue> WriteKeyValueRepo<ToKey, ToValue>.withMapper(
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
): WriteKeyValueRepo<FromKey, FromValue> = MapperWriteKeyValueRepo(this, mapper)

/**
 * Creates a [MapperWriteKeyValueRepo] from conversion functions. Writes use the forward
 * conversions and events use the reverse conversions. Omitted functions use casts.
 *
 * @param keyFromToTo Converts a caller's key to a stored key.
 * @param valueFromToTo Converts a caller's value to its stored representation.
 * @param keyToToFrom Restores a caller's key from a stored key.
 * @param valueToToFrom Restores a caller's value from its stored representation.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <reified FromKey, reified FromValue, reified ToKey, reified ToValue> WriteKeyValueRepo<ToKey, ToValue>.withMapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
): WriteKeyValueRepo<FromKey, FromValue> = withMapper(
    mapper(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom)
)

/**
 * Shares [mapper] between [MapperReadKeyValueRepo] and [MapperWriteKeyValueRepo].
 * The wrapper delegates whole-store clearing directly because it needs no key conversion.
 *
 * @param to Repository supplying the stored entries and handling all changes.
 * @param mapper Bidirectional conversions used for calls, results and change events.
 */
@Suppress("DELEGATED_MEMBER_HIDES_SUPERTYPE_OVERRIDE")
open class MapperKeyValueRepo<FromKey, FromValue, ToKey, ToValue>(
    private val to: KeyValueRepo<ToKey, ToValue>,
    private val mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
) : KeyValueRepo<FromKey, FromValue>,
    MapperRepo<FromKey, FromValue, ToKey, ToValue> by mapper,
    ReadKeyValueRepo<FromKey, FromValue> by MapperReadKeyValueRepo(to, mapper),
    WriteKeyValueRepo<FromKey, FromValue> by MapperWriteKeyValueRepo(to, mapper) {
    /** Clears the delegate directly without enumerating or converting its keys. */
    override suspend fun clear() {
        to.clear()
    }
}

/** Uses [mapper] for queries, mutations and change notifications on this [KeyValueRepo]. */
@Suppress("NOTHING_TO_INLINE")
inline fun <FromKey, FromValue, ToKey, ToValue> KeyValueRepo<ToKey, ToValue>.withMapper(
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
): KeyValueRepo<FromKey, FromValue> = MapperKeyValueRepo(this, mapper)

/**
 * Creates a [MapperKeyValueRepo] with shared conversions for reads, writes and events.
 * Supply functions for incompatible key and value types. Omitted functions use casts.
 *
 * @param keyFromToTo Converts a caller's key to a stored key.
 * @param valueFromToTo Converts a caller's value to its stored representation.
 * @param keyToToFrom Restores a caller's key from a stored key.
 * @param valueToToFrom Restores a caller's value from its stored representation.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <reified FromKey, reified FromValue, reified ToKey, reified ToValue> KeyValueRepo<ToKey, ToValue>.withMapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
): KeyValueRepo<FromKey, FromValue> = withMapper(
    mapper(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom)
)
