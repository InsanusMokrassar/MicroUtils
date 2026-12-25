package full

import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValuesRepoTests
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo

/** Exercise the read and write adapters over a KV store that can preserve every occurrence. */
class KeyValuesFromKeyValueContractTests : CommonKeyValuesRepoTests() {
    /** Keep the concurrent scenario small for the list adapter. */
    override val testSequencesSize = 8

    /** Exercise replacement and ordering with short lists in this fixture. */
    override val testValuesPerKey = testSequencesSize

    /** Use list storage so the adapter can preserve duplicates. */
    override val repoCreator: suspend () -> KeyValuesRepo<String, String> = {
        MapKeyValueRepo<String, List<String>>().asKeyValuesRepo()
    }
}
