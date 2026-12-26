package dev.inmo.micro_utils.repos.versions

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.set

/**
 * Looks up versions by the exact table name in [keyValueStore]. The migration receiver
 * does not participate in the key. Use separate stores or distinct names when different
 * databases contain tables with the same name.
 *
 * @param keyValueStore Holds integer versions indexed by table name.
 * @param database Receiver for the migration callbacks.
 */
class KeyValueBasedVersionsRepoProxy<T>(
    private val keyValueStore: KeyValueRepo<String, Int>,
    /** Receives migration callbacks while the key-value store tracks their progress. */
    override val database: T
) : StandardVersionsRepoProxy<T> {
    /** Reads the entry named [tableName], returning `null` when the store has no such key. */
    override suspend fun getTableVersion(tableName: String): Int? = keyValueStore.get(tableName)

    /** Writes [version] under [tableName] using a single key-value assignment. */
    override suspend fun updateTableVersion(tableName: String, version: Int) { keyValueStore.set(tableName, version) }
}
