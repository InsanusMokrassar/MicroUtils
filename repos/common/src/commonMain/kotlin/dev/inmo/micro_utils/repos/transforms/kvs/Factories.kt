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
 * @param listToValuesIterable Builds the collection to write back. Preserve the supplied order
 * of distinct values so the existing elements remain a prefix after each append.
 */
fun <K, V, VI : Iterable<V>> KeyValueRepo<K, VI>.asKeyValuesRepo(
    listToValuesIterable: suspend (List<V>) -> VI
): KeyValuesFromKeyValueRepo<K, V, VI> = KeyValuesFromKeyValueRepo(this, listToValuesIterable)

/**
 * Adapts a list-valued repository by retaining the first occurrence of each value per key.
 */
@JvmName("asListKeyValuesRepo")
@JsName("asListKeyValuesRepo")
fun <K, V> KeyValueRepo<K, List<V>>.asKeyValuesRepo(): KeyValuesFromKeyValueRepo<K, V, List<V>> = asKeyValuesRepo { it }

/**
 * Stores the distinct values in insertion order. Appending an existing value leaves the set
 * unchanged and produces no addition event. The backing repository must preserve iteration
 * order even when replacing a set with the same elements in a different order.
 */
@JvmName("asSetKeyValuesRepo")
@JsName("asSetKeyValuesRepo")
fun <K, V> KeyValueRepo<K, Set<V>>.asKeyValuesRepo(): KeyValuesFromKeyValueRepo<K, V, Set<V>> = asKeyValuesRepo { it.toSet() }
