package dev.inmo.micro_utils.repos.common.tests

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.time.Duration.Companion.seconds

/**
 * Subscribe before the first write, let pending collectors run and stop listening before
 * comparing the exact events. The supplied flow must be ready to receive at subscription.
 */
suspend fun <T> Flow<T>.recordDuring(action: suspend () -> Unit): List<T> = coroutineScope {
    val events = mutableListOf<T>()
    val listener = launch(
        context = Dispatchers.Unconfined,
        start = CoroutineStart.UNDISPATCHED
    ) {
        this@recordDuring.toList(destination = events)
    }

    try {
        action()
        yield()
    } finally {
        listener.cancelAndJoin()
    }
    events
}

/**
 * Runs each inherited contract against a fresh store. A fixture can pair separate read and
 * write implementations over the same storage or wrap that storage in a scoped cache.
 */
abstract class CommonRepoTests<T> {
    /** Number of entries exercised by the sequential and concurrent stress cases. */
    protected open val testSequencesSize = 1000

    /** Creates one empty fixture with independent data and notifications. */
    protected abstract val repoCreator: suspend () -> T

    /** Override to bind the fixture lifetime to the test or exercise several implementations. */
    protected open suspend fun TestScope.runForEachRepo(test: suspend TestScope.(T) -> Unit) {
        test(repoCreator())
    }

    /** Keeps one coroutine test boundary for all fixtures, including on JavaScript. */
    protected fun contract(test: suspend TestScope.(T) -> Unit): TestResult = runTest(timeout = 240.seconds) {
        runForEachRepo(test = test)
    }
}
