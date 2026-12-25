package full

import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.DelegateBasedCRUDRepo
import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.ReadMapKeyValueRepo
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests
import dev.inmo.micro_utils.repos.transforms.crud.asReadCRUDRepo

/** Run the read contract through the KV adapter and use a CRUD writer to supply records. */
class CRUDFromKeyValueContractTests : CommonCRUDRepoTests() {
    /** Exercise several generated IDs in both read and write cases. */
    override val testSequencesSize = 8

    /** Sequential reads and mutations use the same map of registered records. */
    override val repoCreator: suspend () -> CRUDRepo<Registered, String, New> = {
        val data = mutableMapOf<String, Registered>()
        DelegateBasedCRUDRepo(
            readDelegate = ReadMapKeyValueRepo(map = data).asReadCRUDRepo(),
            writeDelegate = MapCRUDRepo<Registered, String, New>(
                map = data,
                updateCallback = { input, id, _ ->
                    Registered(
                        id = id,
                        data = input.data
                    )
                }
            ) { input ->
                val id = size.toString()
                id to Registered(
                    id = id,
                    data = input.data
                )
            }
        )
    }
}
