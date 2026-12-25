package full

import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValuesRepoTests
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo

/** Exercise the read and write adapters over a list-valued KV store. */
class KeyValuesFromKeyValueContractTests : CommonKeyValuesRepoTests() {
    /** Keep the concurrent scenario small for the list adapter. */
    override val testSequencesSize = 8

    /** Exercise replacement and ordering with short lists in this fixture. */
    override val testValuesPerKey = testSequencesSize

    /** Let the adapter enforce uniqueness over ordinary lists. */
    override val repoCreator: suspend () -> KeyValuesRepo<String, String> = {
        MapKeyValueRepo<String, List<String>>().asKeyValuesRepo()
    }
}
