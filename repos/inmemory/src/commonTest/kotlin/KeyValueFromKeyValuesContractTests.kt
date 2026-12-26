package full

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.common.tests.KeyValueRepoTests
import dev.inmo.micro_utils.repos.transforms.kv.asKeyValueRepo

/** Check the KV view of list storage, including deletion and whole-list events. */
class KeyValueFromKeyValuesContractTests : KeyValueRepoTests<List<String>>() {
    /** Run repeated replacements with several lists. */
    override val testSequencesSize = 8

    /** Use a repository that supplies snapshots of each list write. */
    override val repoCreator: suspend () -> KeyValueRepo<String, List<String>> = {
        MapKeyValuesRepo<String, String>().asKeyValueRepo()
    }

    /** Distinguish an assignment of a complete list from individual occurrence events. */
    override fun value(text: String): List<String> = listOf(
        text,
        text,
        "tail"
    )

    /** The underlying one-to-many repository stores only the first copy of each element. */
    override fun stored(
        key: String,
        input: List<String>
    ): List<String> = input.distinct()
}
