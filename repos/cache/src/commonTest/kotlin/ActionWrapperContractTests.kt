import dev.inmo.micro_utils.repos.cache.fallback.ActionWrapper
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Check how both source policies distinguish a valid cache miss from an unavailable source. */
class ActionWrapperContractTests {
    /** Run each policy with enough virtual time for immediate results. */
    private val wrappers = listOf(
        ActionWrapper.Direct,
        ActionWrapper.Timeouted(timeoutMillis = 100)
    )

    /** An empty lookup and an ordinary result are both successful and neither is retried. */
    @Test
    fun preservesSuccessfulResults() = runTest {
        for (wrapper in wrappers) {
            var calls = 0
            val found = wrapper.wrap {
                calls++
                "value"
            }
            val missing = wrapper.wrap<String?> {
                calls++
                null
            }
            assertEquals(
                expected = "value",
                actual = found.getOrThrow()
            )
            assertNull(actual = missing.getOrThrow())
            assertEquals(
                expected = 2,
                actual = calls
            )
        }
    }

    /** Both policies expose the source exception in the failed result. */
    @Test
    fun reportsSourceErrors() = runTest {
        val failure = IllegalStateException("Unavailable")
        for (wrapper in wrappers) {
            val result = wrapper.wrap<String> {
                throw failure
            }
            val error = assertIs<IllegalStateException>(value = result.exceptionOrNull())
            assertEquals(
                expected = failure.message,
                actual = error.message
            )
        }
    }

    /** A call exceeding the configured deadline yields a failure instead of a late result. */
    @Test
    fun reportsTimeout() = runTest {
        val result = ActionWrapper.Timeouted(timeoutMillis = 10).wrap {
            delay(timeMillis = 20)
            "late"
        }
        assertIs<TimeoutCancellationException>(value = result.exceptionOrNull())
    }
}
