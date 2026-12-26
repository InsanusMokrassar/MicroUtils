package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.repos.common.tests.CommonKeyValuesRepoTests
import dev.inmo.micro_utils.repos.onetomany.OneToManyAndroidRepo
import kotlinx.serialization.builtins.serializer
import org.junit.Rule

/** Runs the ordered, distinct value contracts through the SQLite repository's JSON factory. */
class OneToManyAndroidRepoTests : CommonKeyValuesRepoTests() {
    /** Empty database owned by this test case. */
    @get:Rule
    val database = AndroidDatabaseRule()

    /** Keep the concurrent check small while exercising distinct keys. */
    override val testSequencesSize = 5

    /** Exercise replacement and ordering with short lists in this fixture. */
    override val testValuesPerKey = testSequencesSize

    /** Stores each distinct pair as one SQLite row using the public serializers. */
    override val repoCreator: suspend () -> KeyValuesRepo<String, String> = {
        OneToManyAndroidRepo(
            tableName = "pairs",
            keySerializer = String.serializer(),
            valueSerializer = String.serializer(),
            helper = database.helper.sqlOpenHelper
        )
    }
}
