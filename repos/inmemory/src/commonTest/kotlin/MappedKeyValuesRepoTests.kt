package full

import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValuesRepoTests
import dev.inmo.micro_utils.repos.mappers.withMapper

/** Check conversions of individual elements, whole lists and keys across both mapper delegates. */
class MappedKeyValuesRepoTests : CommonKeyValuesRepoTests() {
    /** Bound the number of simultaneous writes to the mapped store. */
    override val testSequencesSize = 8

    /** Exercise replacement and ordering with short lists in this fixture. */
    override val testValuesPerKey = testSequencesSize

    /** Preserve key ordering while distinguishing the stored representation from the public one. */
    override val repoCreator: suspend () -> KeyValuesRepo<String, String> = {
        MapKeyValuesRepo<String, String>().withMapper<String, String, String, String>(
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
