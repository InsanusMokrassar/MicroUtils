package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.common.*

/**
 * Converts between the types exposed by a repository wrapper and those used by its delegate.
 * The `toOut` functions prepare arguments for the delegate. The `toInner` functions restore
 * the caller's representation for results and events.
 *
 * Key conversions must round-trip and keep distinct keys distinct. Value conversions must
 * preserve equality for lookups and removals by value. The defaults cast their receivers,
 * so override both directions for incompatible types. Conversion failures propagate to the
 * operation or flow collector that requested the conversion.
 *
 * @param FromKey Key or ID exposed by the wrapper.
 * @param FromValue Value or registered object exposed by the wrapper.
 * @param ToKey Key or ID accepted by the delegate.
 * @param ToValue Value or registered object stored by the delegate.
 */
@Suppress("UNCHECKED_CAST")
interface MapperRepo<FromKey, FromValue, ToKey, ToValue> {
    /** Adapts [toOutKey] and [toInnerKey] to a two-way suspending key mapper. */
    val keyMapper: SimpleSuspendableMapper<FromKey, ToKey>
        get() = simpleSuspendableMapper(
            { it.toInnerKey() },
            { it.toOutKey() }
        )
    
    /** Adapts [toOutValue] and [toInnerValue] to a two-way suspending value mapper. */
    val valueMapper: SimpleSuspendableMapper<FromValue, ToValue>
        get() = simpleSuspendableMapper(
            { it.toInnerValue() },
            { it.toOutValue() }
        )

    /** Converts a caller's key into the delegate's lookup key. */
    suspend fun FromKey.toOutKey() = this as ToKey
    
    /** Converts a caller's value into the delegate's representation for writes and filters. */
    suspend fun FromValue.toOutValue() = this as ToValue

    /** Restores a delegate key to the form used by callers, including keys in events. */
    suspend fun ToKey.toInnerKey() = this as FromKey
    
    /** Restores a stored value to the form exposed in results and events. */
    suspend fun ToValue.toInnerValue() = this as FromValue

    /** Provides the factory for constructing a mapper from four suspending conversions. */
    companion object
}

/**
 * Calls the supplied suspending function for each conversion. No conversion is inferred
 * from its inverse, so the caller must supply consistent pairs.
 *
 * @param keyFromToTo Converts caller keys to delegate keys.
 * @param valueFromToTo Converts caller values to delegate values.
 * @param keyToToFrom Restores caller keys from delegate keys.
 * @param valueToToFrom Restores caller values from delegate values.
 */
class SimpleMapperRepo<FromKey, FromValue, ToKey, ToValue>(
    private val keyFromToTo: suspend FromKey.() -> ToKey,
    private val valueFromToTo: suspend FromValue.() -> ToValue,
    private val keyToToFrom: suspend ToKey.() -> FromKey,
    private val valueToToFrom: suspend ToValue.() -> FromValue
) : MapperRepo<FromKey, FromValue, ToKey, ToValue> {
    /** Applies [keyFromToTo] to this lookup key. */
    override suspend fun FromKey.toOutKey(): ToKey = keyFromToTo()
    /** Applies [valueFromToTo] to this input or filter value. */
    override suspend fun FromValue.toOutValue(): ToValue = valueFromToTo()
    /** Applies [keyToToFrom] to this returned key. */
    override suspend fun ToKey.toInnerKey(): FromKey = keyToToFrom()
    /** Applies [valueToToFrom] to this returned value. */
    override suspend fun ToValue.toInnerValue(): FromValue = valueToToFrom()
}

/** Creates a [SimpleMapperRepo] with explicit forward and reverse functions for keys and values. */
operator fun <FromKey, FromValue, ToKey, ToValue> MapperRepo.Companion.invoke(
    keyFromToTo: suspend FromKey.() -> ToKey,
    valueFromToTo: suspend FromValue.() -> ToValue,
    keyToToFrom: suspend ToKey.() -> FromKey,
    valueToToFrom: suspend ToValue.() -> FromValue
) = SimpleMapperRepo(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom)

/**
 * Creates a [MapperRepo] that casts between representations for each omitted conversion.
 * Supply converters for any incompatible types. A failed cast surfaces when that direction
 * is first used with an incompatible value.
 *
 * @param keyFromToTo Converts caller keys to delegate keys.
 * @param valueFromToTo Converts caller values to delegate values.
 * @param keyToToFrom Restores caller keys from delegate keys.
 * @param valueToToFrom Restores caller values from delegate values.
 */
inline fun <reified FromKey, reified FromValue, reified ToKey, reified ToValue> mapper(
    noinline keyFromToTo: suspend FromKey.() -> ToKey = { this as ToKey },
    noinline valueFromToTo: suspend FromValue.() -> ToValue = { this as ToValue },
    noinline keyToToFrom: suspend ToKey.() -> FromKey = { this as FromKey },
    noinline valueToToFrom: suspend ToValue.() -> FromValue = { this as FromValue },
) = MapperRepo(keyFromToTo, valueFromToTo, keyToToFrom, valueToToFrom)
