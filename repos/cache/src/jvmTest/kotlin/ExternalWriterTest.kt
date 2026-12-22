import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.MapWriteKeyValuesRepo
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheWriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.full.FullWriteKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullWriteKeyValuesCacheRepo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals

/** Check whether writes bypassing a write-only wrapper reach its separate cache. */
@OptIn(ExperimentalCoroutinesApi::class)
class ExternalWriterTest {
    /** A readable source can supply its final snapshot after a direct external addition. */
    @Test
    fun externalAppendWithReadAccess() = checkExternalAppend(readable = true)

    /** Set MICRO_UTILS_TEST_EXTERNAL_WRITES=true to reproduce the missing update for a write-only source. */
    @Test
    fun externalAppendWithoutReadAccess() {
        assumeTrue(
            "Enable the known write-only cache failure with MICRO_UTILS_TEST_EXTERNAL_WRITES=true",
            System.getenv("MICRO_UTILS_TEST_EXTERNAL_WRITES").toBoolean()
        )
        checkExternalAppend(readable = false)
    }

    /** Compare the backing lists after every observer has processed the addition. */
    private fun checkExternalAppend(readable: Boolean) = runTest {
        val stale = mutableListOf<String>()
        for (name in listOf(
            "Full",
            "DirectFull",
            "AutoRecache"
        )) {
            val data = mutableMapOf<Int, MutableList<Int>>()
            val source: WriteKeyValuesRepo<Int, Int> = if (readable) {
                MapKeyValuesRepo(map = data)
            } else {
                MapWriteKeyValuesRepo(map = data)
            }
            val cache = MapKeyValueRepo<Int, List<Int>>()
            val repo: WriteKeyValuesRepo<Int, Int> = when (name) {
                "Full" -> FullWriteKeyValuesCacheRepo(
                    parentRepo = source,
                    kvCache = cache,
                    scope = backgroundScope
                )
                "DirectFull" -> DirectFullWriteKeyValuesCacheRepo(
                    parentRepo = source,
                    kvCache = cache,
                    scope = backgroundScope
                )
                else -> AutoRecacheWriteKeyValuesRepo(
                    originalRepo = source,
                    scope = backgroundScope,
                    kvCache = cache
                )
            }

            runCurrent()
            repo.set(toSet = mapOf(pair = 1 to listOf(element = 7)))
            runCurrent()
            assertEquals(
                expected = data.toMap(),
                actual = cache.getAll()
            )
            source.add(toAdd = mapOf(pair = 1 to listOf(element = 8)))
            runCurrent()
            if (data != cache.getAll()) stale.add(element = name)
        }
        assertEquals(
            expected = emptyList(),
            actual = stale
        )
    }
}
