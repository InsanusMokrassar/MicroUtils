package full

import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests
import dev.inmo.micro_utils.repos.mappers.withMapper

/** Run CRUD operations and notifications through all three conversions of the mapped store. */
class MappedCRUDRepoTests : CommonCRUDRepoTests() {
    /** Include multiple operations on different IDs in the stress tests. */
    override val testSequencesSize = 8

    /** Use pairs and raw text internally and public IDs without the stored prefix. */
    override val repoCreator: suspend () -> CRUDRepo<Registered, String, New> = {
        val source = MapCRUDRepo<Pair<String, String>, String, String>(
            updateCallback = { text, id, _ ->
                id to text
            }
        ) { text ->
            val id = "id-$size"
            id to (id to text)
        }
        source.withMapper<String, Registered, New, String, Pair<String, String>, String>(
            keyFromToTo = {
                "id-$this"
            },
            keyToToFrom = {
                removePrefix(prefix = "id-")
            },
            valueFromToTo = {
                "id-$id" to data
            },
            valueToToFrom = {
                Registered(
                    id = first.removePrefix(prefix = "id-"),
                    data = second
                )
            },
            inputFromToTo = {
                data
            },
            inputToToFrom = {
                New(data = this)
            }
        )
    }
}
