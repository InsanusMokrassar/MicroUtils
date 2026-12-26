package full

import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValuesRepoTests
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo

/** Run the same ordered, distinct-value contracts against the set-backed adapter. */
class SetKeyValuesFromKeyValueContractTests : CommonKeyValuesRepoTests() {
    /** Keep the stress case comparable to the list-backed adapter. */
    override val testSequencesSize = 8

    /** Exercise several ordered elements in each set. */
    override val testValuesPerKey = testSequencesSize

    /** Use the factory that turns complete replacement lists into insertion-ordered sets. */
    override val repoCreator: suspend () -> KeyValuesRepo<String, String> = {
        MapKeyValueRepo<String, Set<String>>().asKeyValuesRepo()
    }
}
