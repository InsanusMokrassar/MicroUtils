package dev.inmo.micro_utils.repos.transforms.kv

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.ReadCRUDRepo
import dev.inmo.micro_utils.repos.ReadKeyValueRepo
import dev.inmo.micro_utils.repos.ReadKeyValuesRepo
import kotlin.js.JsName
import kotlin.jvm.JvmName

/**
 * Wraps this [ReadKeyValuesRepo] as a [ReadKeyValueFromKeyValuesRepo],
 * exposing each key mapped to a [List] of all associated values.
 *
 * @param K The type of keys
 * @param V The type of individual values
 * @return [ReadKeyValueFromKeyValuesRepo] delegating to this repo
 */
fun <K, V> ReadKeyValuesRepo<K, V>.asReadKeyValueRepo() = ReadKeyValueFromKeyValuesRepo(this)

/**
 * Exposes this [KeyValuesRepo] as a read-write repository of lists.
 * Assignments retain the first occurrence of each value in order.
 * Assigning an empty list through the adapter deletes the key, so reading it returns `null`.
 * Sources with [KeyValuesRepo.onListsChanged] report one event per changed key and write.
 * Other sources can report multiple assignments or an intermediate removal for one replacement.
 *
 * @param K The type of keys
 * @param V The type of individual values
 * @return [KeyValueFromKeyValuesRepo] delegating to this repo
 */
fun <K, V> KeyValuesRepo<K, V>.asKeyValueRepo() = KeyValueFromKeyValuesRepo(this)

/**
 * Uses the IDs of this [ReadCRUDRepo] as keys and its stored objects as values.
 *
 * @param K Stored object type, exposed as the value.
 * @param V Object ID type, exposed as the key.
 * @return A [ReadKeyValueFromCRUDRepo] reading from this repository.
 */
fun <K, V> ReadCRUDRepo<K, V>.asReadKeyValueRepo() = ReadKeyValueFromCRUDRepo(this)
