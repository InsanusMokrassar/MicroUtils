package full

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValueRepoTests
import dev.inmo.micro_utils.repos.mappers.withMapper

/** Exercise both mapper delegates, including conversion of filtered keys and change events. */
class MappedKeyValueRepoTests : CommonKeyValueRepoTests() {
    /** Retain multiple replacements without repeating the full backing map stress workload. */
    override val testSequencesSize = 8

    /** Store keys and values with distinct prefixes so missing conversions are observable. */
    override val repoCreator: suspend () -> KeyValueRepo<String, String> = {
        MapKeyValueRepo<String, String>().withMapper<String, String, String, String>(
            keyFromToTo = {
                "key-$this"
            },
            keyToToFrom = {
                removePrefix(prefix = "key-")
            },
            valueFromToTo = {
                "value-$this"
            },
            valueToToFrom = {
                removePrefix(prefix = "value-")
            }
        )
    }
}
