package dev.inmo.micro_utils.repos.mappers

import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.repos.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Converts query keys and filters, then maps each result from [to] individually. The
 * delegate determines list order and page boundaries. Conversions must preserve distinct keys and values.
 *
 * @param to Repository holding the original lists.
 * @param mapper Converts keys and individual list elements in both directions.
 */
open class MapperReadKeyValuesRepo<FromKey, FromValue, ToKey, ToValue>(
    private val to: ReadKeyValuesRepo<ToKey, ToValue>,
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
) : ReadKeyValuesRepo<FromKey, FromValue>, MapperRepo<FromKey, FromValue, ToKey, ToValue> by mapper {
    /** Reads the converted key and maps each occurrence on the returned page in order. */
    override suspend fun get(
        k: FromKey,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<FromValue> = to.get(
        k.toOutKey(),
        pagination,
        reversed
    ).let {
        it.changeResultsUnchecked(
            it.results.map { it.toInnerValue() }
        )
    }

    /** Converts the delegate's page of distinct keys, preserving its total and order. */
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

    /** Maps [v] before filtering and converts each matching key on the delegate's page. */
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

    /** Tests the converted key directly in the delegate. */
    override suspend fun contains(k: FromKey): Boolean = to.contains(k.toOutKey())
    /** Converts both the key and the element before testing membership. */
    override suspend fun contains(k: FromKey, v: FromValue): Boolean = to.contains(k.toOutKey(), v.toOutValue())

    /** Uses the delegate's total number of distinct pairs without reading the lists. */
    override suspend fun count(): Long = to.count()
    /** Asks the delegate for the length of the list under the converted key. */
    override suspend fun count(k: FromKey): Long = to.count(k.toOutKey())
}

/** Exposes [MapperReadKeyValuesRepo] with [mapper] handling keys and values for every query. */
@Suppress("NOTHING_TO_INLINE")
inline fun <FromKey, FromValue, ToKey, ToValue> ReadKeyValuesRepo<ToKey, ToValue>.withMapper(
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
): ReadKeyValuesRepo<FromKey, FromValue> = MapperReadKeyValuesRepo(this, mapper)

/**
 * Creates a [MapperReadKeyValuesRepo] from conversion functions. Keys and value filters use
 * the forward conversions. Results use the reverse conversions. Omitted functions use casts.
 *
 * @param keyFromToTo Converts a caller's key to a stored key.
 * @param valueFromToTo Converts a caller's value to its stored representation.
 * @param keyToToFrom Restores a caller's key from a stored key.
 * @param valueToToFrom Restores a caller's value from its stored representation.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <reified FromKey, reified FromValue, reified ToKey, reified ToValue> ReadKeyValuesRepo<ToKey, ToValue>.withMapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
): ReadKeyValuesRepo<FromKey, FromValue> = withMapper(
    mapper(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom)
)

/**
 * Converts each key and each list element before passing the batch to [to]. Conversions
 * retain list order. The delegate ignores repeated values. Distinct keys must stay distinct because each
 * batch is rebuilt as a map. Events are converted back as they are collected.
 *
 * @param to Repository handling all changes and supplying the notification flows.
 * @param mapper Converts keys and individual elements between exposed and stored types.
 */
open class MapperWriteKeyValuesRepo<FromKey, FromValue, ToKey, ToValue>(
    private val to: WriteKeyValuesRepo<ToKey, ToValue>,
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
) : WriteKeyValuesRepo<FromKey, FromValue>, MapperRepo<FromKey, FromValue, ToKey, ToValue> by mapper {
    /** Map each complete snapshot, retaining deletion markers and equal assignments. */
    override val onListsChanged = to.onListsChanged?.map { changes ->
        changes.entries.associate { (key, values) ->
            key.toInnerKey() to values?.map {
                it.toInnerValue()
            }
        }
    }

    /** Preserve separate assignment streams when the backing KV source has no combined snapshots. */
    override val onListAssigned = to.onListAssigned?.map { (key, values) ->
        key.toInnerKey() to values.map {
            it.toInnerValue()
        }
    }

    /** Converts the key and element of each addition event. */
    override val onNewValue: Flow<Pair<FromKey, FromValue>> = to.onNewValue.map { (k, v) ->
        k.toInnerKey() to v.toInnerValue()
    }
    /** Converts each removed occurrence reported by the delegate. */
    override val onValueRemoved: Flow<Pair<FromKey, FromValue>> = to.onValueRemoved.map { (k, v) ->
        k.toInnerKey() to v.toInnerValue()
    }
    /** Maps the cleared key without loading its previous list. */
    override val onDataCleared: Flow<FromKey> = to.onDataCleared.map { k ->
        k.toInnerKey()
    }

    /** Converts every list in order and passes all appends to the delegate in one call. */
    override suspend fun add(toAdd: Map<FromKey, List<FromValue>>) = to.add(
        toAdd.map { (k, v) ->
            k.toOutKey() to v.map { it.toOutValue() }
        }.toMap()
    )

    /** Converts the requested keys and elements before the delegate removes matching occurrences. */
    override suspend fun remove(toRemove: Map<FromKey, List<FromValue>>) = to.remove(
        toRemove.map { (k, v) ->
            k.toOutKey() to v.map { it.toOutValue() }
        }.toMap()
    )

    /** Converts [v] once and asks the delegate to remove every occurrence across all keys. */
    override suspend fun removeWithValue(v: FromValue) = to.removeWithValue(v.toOutValue())

    /** Maps complete replacement lists in order, retaining empty lists as deletion requests. */
    override suspend fun set(toSet: Map<FromKey, List<FromValue>>) {
        to.set(
            toSet.map { (k, vs) -> k.toOutKey() to vs.map { v -> v.toOutValue() } }.toMap()
        )
    }

    /** Clears the entire list at the converted key. */
    override suspend fun clear(k: FromKey) = to.clear(k.toOutKey())
    /** Converts [v] and asks the delegate to clear every list containing that value. */
    override suspend fun clearWithValue(v: FromValue) = to.clearWithValue(v.toOutValue())
}

/** Adapts writes and change notifications through [mapper] using [MapperWriteKeyValuesRepo]. */
@Suppress("NOTHING_TO_INLINE")
inline fun <FromKey, FromValue, ToKey, ToValue> WriteKeyValuesRepo<ToKey, ToValue>.withMapper(
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
): WriteKeyValuesRepo<FromKey, FromValue> = MapperWriteKeyValuesRepo(this, mapper)

/**
 * Creates a [MapperWriteKeyValuesRepo] from conversion functions. Writes use the forward
 * conversions and events use the reverse conversions. Omitted functions use casts.
 *
 * @param keyFromToTo Converts a caller's key to a stored key.
 * @param valueFromToTo Converts a caller's value to its stored representation.
 * @param keyToToFrom Restores a caller's key from a stored key.
 * @param valueToToFrom Restores a caller's value from its stored representation.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <reified FromKey, reified FromValue, reified ToKey, reified ToValue> WriteKeyValuesRepo<ToKey, ToValue>.withMapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
): WriteKeyValuesRepo<FromKey, FromValue> = withMapper(
    mapper(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom)
)

/**
 * Combines [MapperReadKeyValuesRepo] and [MapperWriteKeyValuesRepo] over the same lists.
 * Both delegates share the key and element conversions used for queries, writes and events.
 *
 * @param to Repository that owns the ordered lists.
 * @param mapper Bidirectional conversions for keys and individual list elements.
 */
@Suppress("DELEGATED_MEMBER_HIDES_SUPERTYPE_OVERRIDE")
open class MapperKeyValuesRepo<FromKey, FromValue, ToKey, ToValue>(
    private val to: KeyValuesRepo<ToKey, ToValue>,
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
) : KeyValuesRepo<FromKey, FromValue>,
    MapperRepo<FromKey, FromValue, ToKey, ToValue> by mapper,
    ReadKeyValuesRepo<FromKey, FromValue> by MapperReadKeyValuesRepo(to, mapper),
    WriteKeyValuesRepo<FromKey, FromValue> by MapperWriteKeyValuesRepo(to, mapper)

/** Uses [mapper] for queries, mutations and change notifications on this [KeyValuesRepo]. */
@Suppress("NOTHING_TO_INLINE")
inline fun <FromKey, FromValue, ToKey, ToValue> KeyValuesRepo<ToKey, ToValue>.withMapper(
    mapper: MapperRepo<FromKey, FromValue, ToKey, ToValue>
): KeyValuesRepo<FromKey, FromValue> = MapperKeyValuesRepo(this, mapper)

/**
 * Creates a [MapperKeyValuesRepo] with shared conversions for reads, writes and events.
 * Supply functions for incompatible key and value types. Omitted functions use casts.
 *
 * @param keyFromToTo Converts a caller's key to a stored key.
 * @param valueFromToTo Converts a caller's value to its stored representation.
 * @param keyToToFrom Restores a caller's key from a stored key.
 * @param valueToToFrom Restores a caller's value from its stored representation.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun <reified FromKey, reified FromValue, reified ToKey, reified ToValue> KeyValuesRepo<ToKey, ToValue>.withMapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
): KeyValuesRepo<FromKey, FromValue> = withMapper(
    mapper(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom)
)
