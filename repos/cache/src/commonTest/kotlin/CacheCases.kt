import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlin.test.fail

/**
 * Runs one inherited test over independently constructed caches.
 *
 * @property scope Test whose virtual clock drives the cache.
 * @property source Creates a new backing store per case.
 * @property test Contract to run against the cache returned by each factory.
 */
internal class CacheCases<R, V>(
    private val scope: TestScope,
    private val source: suspend () -> R,
    private val test: suspend CacheFixture<R, V>.(R) -> Unit,
) {
    /**
     * Deliver source notifications eagerly for caches that mirror writes asynchronously.
     * Stop all background collectors before starting another case, even on assertion failure.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun check(
        name: String,
        create: CacheFixture<R, V>.() -> R,
    ) {
        val job = Job(parent = scope.backgroundScope.coroutineContext.job)
        try {
            val fixture = CacheFixture<R, V>(
                source = source(),
                scope = scope.backgroundScope + job + UnconfinedTestDispatcher(scheduler = scope.testScheduler),
            )
            fixture.test(fixture.create())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            fail(
                message = "$name failed: ${failure.message}",
                cause = failure,
            )
        } finally {
            job.cancelAndJoin()
        }
    }
}
