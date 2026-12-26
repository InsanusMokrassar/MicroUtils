package dev.inmo.micro_utils.repos.exposed.onetomany

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Capture the results of list writes in the same transactions as the mutations. Serialize commits
 * and snapshot publication for this repository instance. Individual flows may suspend, so publish
 * them only after unlocking.
 *
 * @param source Table supplying the row order and the key and value mappings.
 */
internal class ExposedListChanges<Key, Value>(
    private val source: AbstractExposedReadKeyValuesRepo<Key, Value>,
) {
    /** Keep the order of writes without waiting for a subscriber inside the write lock. */
    private val changes = MutableSharedFlow<Map<Key, List<Value>?>>(extraBufferCapacity = Int.MAX_VALUE)

    /** Completed writes, with each key represented at most once per operation. */
    val flow = changes.asSharedFlow()

    /** Protect the interval between committing a write and publishing its result. */
    private val writers = Mutex()

    /** Scope nested calls to this repository only, including when a subclass overrides add or clear. */
    private val operationKey = object : CoroutineContext.Key<Operation> {
    }

    /** Collect committed steps of a compound operation without exposing intermediate clears. */
    private inner class Operation : AbstractCoroutineContextElement(operationKey) {
        /** Later steps replace earlier snapshots for the same key. */
        val lists = mutableMapOf<Key, List<Value>?>()

        /** Even a missing key gets a clear call before the default set attempts its first insert. */
        val attempted = mutableSetOf<Key>()

        /** Keep individual events in the original order, including committed partial writes. */
        val notifications = mutableListOf<suspend () -> Unit>()
    }

    /** Load each requested key's values in first-seen order, batching long predicates for SQLite. */
    private fun Transaction.storedValues(keys: Collection<Key>): Map<Key, MutableSet<Value>> = with(receiver = source) {
        val result = keys.associateWith {
            mutableSetOf<Value>()
        }
        result.keys.chunked(size = keysPerQuery).forEach { batch ->
            selectAll().where(predicate = selectByIds(batch)).forEach {
                result.getValue(key = it.asKey).add(element = it.asObject)
            }
        }
        result
    }

    /** Only retain results from a transaction that returned successfully, including after retries. */
    private fun <T> commit(
        affected: (T) -> Collection<Key>,
        statement: Transaction.() -> T,
    ): Pair<T, Map<Key, List<Value>?>> = transaction(db = source.database) {
        val result = statement()
        result to if (changes.subscriptionCount.value == 0) {
            emptyMap()
        } else {
            storedValues(keys = affected(result)).mapValues { (_, values) ->
                if (values.isEmpty()) null else values.toList()
            }
        }
    }

    /** Publish a single transaction immediately or add its results to the enclosing [batch]. */
    suspend fun <T> write(
        affected: (T) -> Collection<Key>,
        statement: Transaction.() -> T,
        notify: suspend (T) -> Unit,
    ) {
        val operation = currentCoroutineContext()[operationKey]
        if (operation != null) {
            val (result, lists) = commit(
                affected = affected,
                statement = statement,
            )
            operation.lists.putAll(from = lists)
            operation.notifications.add {
                notify(result)
            }
            return
        }

        val result = writers.withLock {
            val (result, lists) = commit(
                affected = affected,
                statement = statement,
            )
            if (lists.isNotEmpty()) changes.tryEmit(value = lists)
            result
        }
        notify(result)
    }

    /** Check existing and incoming pairs under the write lock. Only successful inserts cause events. */
    suspend fun add(
        toAdd: Map<Key, List<Value>>,
        onNewValue: FlowCollector<Pair<Key, Value>>,
        insertRow: (Key, Value, UpdateBuilder<Int>) -> Unit,
    ) = write(
        affected = { added ->
            added.map {
                it.first
            }
        },
        statement = {
            val additions = toAdd.filterValues {
                it.isNotEmpty()
            }
            val stored = storedValues(keys = additions.keys)
            additions.flatMap { (key, values) ->
                val seen = stored.getValue(key = key)
                values.mapNotNull { value ->
                    if (!seen.add(element = value)) return@mapNotNull null

                    val inserted = source.insert {
                        insertRow(
                            key,
                            value,
                            it,
                        )
                    }
                    if (inserted.insertedCount > 0) key to value else null
                }
            }
        }
    ) { added ->
        added.forEach {
            onNewValue.emit(value = it)
        }
    }

    /** Keep explicit clear events even for absent keys, and snapshot only actual deletions. */
    suspend fun clear(
        key: Key,
        onDataCleared: FlowCollector<Key>,
    ) {
        currentCoroutineContext()[operationKey]?.attempted?.add(element = key)
        write(
            affected = { deleted ->
                if (deleted > 0) listOf(element = key) else emptyList()
            },
            statement = {
                val matched = source.selectById(key)
                source.deleteWhere {
                    matched
                }
            }
        ) {
            onDataCleared.emit(value = key)
        }
    }

    /**
     * Group existing per-key transactions. On success, include the distinct lists for equal assignments
     * skipped by the default set implementation. A failed add still leaves its earlier clears committed.
     */
    suspend fun batch(
        assignments: Map<Key, List<Value>> = emptyMap(),
        action: suspend () -> Unit,
    ) {
        val operation = Operation()
        try {
            writers.withLock {
                try {
                    withContext(context = operation) {
                        action()
                    }
                    if (changes.subscriptionCount.value > 0) {
                        for ((key, values) in assignments) {
                            if (values.isNotEmpty() && key !in operation.attempted) {
                                operation.lists[key] = values.distinct()
                            }
                        }
                    }
                } finally {
                    if (operation.lists.isNotEmpty()) changes.tryEmit(value = operation.lists)
                }
            }
        } finally {
            operation.notifications.forEach {
                it()
            }
        }
    }
}
