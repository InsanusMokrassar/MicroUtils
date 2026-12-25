package full

import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValuesRepoTests
import dev.inmo.micro_utils.repos.exposed.onetomany.ExposedKeyValuesRepo
import java.io.File
import kotlin.test.AfterTest

/** Run the same contract as the abstract table subclass against the public column-based store. */
class PublicExposedKeyValuesRepoTests : CommonKeyValuesRepoTests() {
    /** Each case has a separate SQLite file. */
    private val path = filename()

    /** Limit the extra SQL stress workload while retaining multiple operations per key. */
    override val testSequencesSize = 8

    /** Exercise replacement and ordering with short lists in this fixture. */
    override val testValuesPerKey = testSequencesSize

    /** Use text columns that preserve the string examples supplied by the contract. */
    override val repoCreator: suspend () -> KeyValuesRepo<String, String> = {
        ExposedKeyValuesRepo(
            database = createDatabase(filename = path),
            keyColumnAllocator = {
                text(name = "id")
            },
            valueColumnAllocator = {
                text(name = "data")
            },
            tableName = "entries"
        )
    }

    /** Dispose of the database even when an assertion fails. */
    @AfterTest
    fun cleanUp() {
        File(path).delete()
    }
}
