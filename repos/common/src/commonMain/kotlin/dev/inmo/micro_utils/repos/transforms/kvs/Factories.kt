package dev.inmo.micro_utils.repos.transforms.kvs

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import kotlin.js.JsName
import kotlin.jvm.JvmName

/**
 * Wraps this [ReadKeyValueRepo] (mapping keys to iterables) as a [ReadKeyValuesFromKeyValueRepo],
 * exposing a one-to-many read interface.
 *
 * @param K The type of keys
 * @param V The type of individual values within each iterable
 * @param VI The iterable type storing multiple values per key
 * @return [ReadKeyValuesFromKeyValueRepo] delegating to this repo
 */
fun <K, V, VI : Iterable<V>> ReadKeyValueRepo<K, VI>.asReadKeyValuesRepo() = ReadKeyValuesFromKeyValueRepo(this)

/**
 * Adapts collection-valued entries to individual reads and writes with [KeyValuesFromKeyValueRepo].
 *
 * @param listToValuesIterable Builds the collection to write back. Preserve element order
 * and duplicates so the existing elements remain a prefix after each append.
 */
fun <K, V, VI : Iterable<V>> KeyValueRepo<K, VI>.asKeyValuesRepo(
    listToValuesIterable: suspend (List<V>) -> VI
): KeyValuesFromKeyValueRepo<K, V, VI> = KeyValuesFromKeyValueRepo(this, listToValuesIterable)

/**
 * Uses each stored list directly as the ordered collection for a [KeyValuesFromKeyValueRepo].
 * Repeated values survive the conversion in both directions.
 */
@JvmName("asListKeyValuesRepo")
@JsName("asListKeyValuesRepo")
fun <K, V> KeyValueRepo<K, List<V>>.asKeyValuesRepo(): KeyValuesFromKeyValueRepo<K, V, List<V>> = asKeyValuesRepo { it }

/**
 * Converts each updated list to a set before storing it. This adapter can represent only
 * distinct values. Appending an existing value leaves the set unchanged and produces no
 * addition event. Use a list-backed repository when duplicate counts matter.
 */
@JvmName("asSetKeyValuesRepo")
@JsName("asSetKeyValuesRepo")
fun <K, V> KeyValueRepo<K, Set<V>>.asKeyValuesRepo(): KeyValuesFromKeyValueRepo<K, V, Set<V>> = asKeyValuesRepo { it.toSet() }
