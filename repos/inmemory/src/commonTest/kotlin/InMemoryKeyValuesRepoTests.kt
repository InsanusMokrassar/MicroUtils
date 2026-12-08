package full

import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValuesRepoTests
import dev.inmo.micro_utils.repos.transforms.kv.ReadKeyValueFromKeyValuesRepo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class InMemoryKeyValuesRepoTests : CommonKeyValuesRepoTests() {
    override val repoCreator: suspend () -> KeyValuesRepo<String, String> = { MapKeyValuesRepo() }

    @Test
    fun keyValueViewCountsKeys() = runTest {
        val repo = repoCreator()
        repo.add(mapOf("first" to listOf("one", "two"), "second" to listOf("three")))

        assertEquals(2L, ReadKeyValueFromKeyValuesRepo(repo).count())
    }
}
