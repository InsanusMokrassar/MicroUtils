package full

import dev.inmo.micro_utils.repos.DelegateBasedKeyValueRepo
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.ReadMapCRUDRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValueRepoTests
import dev.inmo.micro_utils.repos.transforms.kv.asReadKeyValueRepo

/** Read through the CRUD adapter and seed the same map through a KV writer. */
class KeyValueFromCRUDContractTests : CommonKeyValueRepoTests() {
    /** Exercise several IDs through the read-only view. */
    override val testSequencesSize = 8

    /** The two halves share their storage and run sequentially in this suite. */
    override val repoCreator: suspend () -> KeyValueRepo<String, String> = {
        val data = mutableMapOf<String, String>()
        DelegateBasedKeyValueRepo(
            readDelegate = ReadMapCRUDRepo(map = data).asReadKeyValueRepo(),
            writeDelegate = MapKeyValueRepo(map = data)
        )
    }
}
