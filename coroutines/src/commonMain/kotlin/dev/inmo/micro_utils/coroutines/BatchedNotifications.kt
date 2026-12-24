package dev.inmo.micro_utils.coroutines

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/**
 * Attach to every source as soon as collection starts, using [subscribeBatches] to keep
 * receiving events while the downstream collector is busy. This lets a notification handler
 * wait for the lock held by the writer that is still publishing events.
 *
 * Each collector owns its subscriptions and an unbounded backlog per source. Cancellation
 * releases them. Events retain their order and multiplicity within each source.
 *
 * @param sources Flows to collect concurrently. There is no ordering across sources.
 * @return A flow of individual events, including the last batch of each completed source.
 */
fun <T> batchedNotifications(vararg sources: Flow<T>): Flow<T> = flow {
    coroutineScope {
        val batches = Channel<List<T>>()
        // Attach hot sources before the collector suspends, including on the first write.
        launch(start = CoroutineStart.UNDISPATCHED) {
            for (source in sources) {
                source.subscribeBatches(scope = this) { batch ->
                    batches.send(element = batch)
                }
            }
        }.invokeOnCompletion {
            batches.close(cause = it)
        }

        // Flow emissions must stay in the collecting coroutine.
        for (batch in batches) {
            for (event in batch) {
                emit(value = event)
            }
        }
    }
}
