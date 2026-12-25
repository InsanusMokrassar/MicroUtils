package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.repos.common.tests.CommonKeyValueRepoTests
import dev.inmo.micro_utils.repos.keyvalue.keyValueStore
import org.junit.Rule

/** Runs the key-value contracts on an empty SharedPreferences store with caching off by default. */
open class AndroidKeyValueStoreTests : CommonKeyValueRepoTests() {
    /** File dedicated to this case and cache mode. */
    @get:Rule
    val preferences = AndroidPreferencesRule()

    /** Select whether individual lookups use the optional in-memory copy. */
    protected open val cacheValues = false

    /** Limit preference writes in the repeated update and deletion checks. */
    override val testSequencesSize = 5

    /** Open a string store through the same factory as application code. */
    override val repoCreator: suspend () -> KeyValueRepo<String, String> = {
        preferences.context.keyValueStore(
            name = preferences.name,
            cacheValues = cacheValues
        )
    }
}
