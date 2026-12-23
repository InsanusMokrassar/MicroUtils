package dev.inmo.micro_utils.fsm.repos.common

import dev.inmo.kslog.common.KSLog
import dev.inmo.micro_utils.fsm.common.State
import dev.inmo.micro_utils.fsm.common.managers.DefaultStatesManager
import dev.inmo.micro_utils.fsm.common.managers.InMemoryDefaultStatesManagerRepo
import dev.inmo.micro_utils.pagination.Pagination
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.KeyValueRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Checks state ownership across context moves and stale removal requests. */
class StateRepositoryTests {
    /** Create distinct state instances even when a context is reused. */
    private fun state(id: String): State = object : State {
        /** The key used by both state stores. */
        override val context = id
    }

    /** R36. A move must remove the old context without removing an unrelated replacement. */
    @Test
    fun R36MoveRemovesOnlyThePreviousOwner() = runTest {
        val previousLogger = KSLog.default
        try {
            KSLog.default = KSLog { _, _, _, _ ->
                // Android host tests have no implementation of android.util.Log.
            }
            verifyContextMove()
        } finally {
            KSLog.default = previousLogger
        }
    }

    /** Move a chain from A to B, then retry the move after another state has claimed A. */
    private suspend fun verifyContextMove() {
        val entries = mutableMapOf<Any, State>()
        val store = object : KeyValueRepo<Any, State> {
            /** The manager accesses the store directly, without observing writes. */
            override val onNewValue = emptyFlow<Pair<Any, State>>()

            /** No listeners are needed to observe the stored keys. */
            override val onValueRemoved = emptyFlow<Any>()

            /** Read the owner of a context. */
            override suspend fun get(k: Any) = entries[k]

            /** Count the active contexts. */
            override suspend fun count() = entries.size.toLong()

            /** Check that a context is active. */
            override suspend fun contains(key: Any) = key in entries

            /** Enumerate contexts in the order requested by the state manager. */
            override suspend fun keys(
                pagination: Pagination,
                reversed: Boolean
            ) = entries.keys.toList().paginate(
                with = pagination,
                reversed = reversed
            )

            /** Enumerate state values in the corresponding key order. */
            override suspend fun values(
                pagination: Pagination,
                reversed: Boolean
            ) = entries.values.toList().paginate(
                with = pagination,
                reversed = reversed
            )

            /** Save the supplied context mappings. */
            override suspend fun set(toSet: Map<Any, State>) {
                entries.putAll(from = toSet)
            }

            /** Delete only the keys supplied by the adapter. */
            override suspend fun unset(toUnset: List<Any>) {
                toUnset.forEach {
                    entries.remove(key = it)
                }
            }
        }
        val repo = KeyValueBasedDefaultStatesManagerRepo(keyValueRepo = store)
        val manager = DefaultStatesManager(repo = repo)
        val previous = state(id = "A")
        val next = state(id = "B")

        manager.startChain(state = previous)
        manager.update(
            old = previous,
            new = next
        )

        assertNull(actual = repo.getContextState(context = "A"))
        assertEquals(
            expected = listOf(element = next),
            actual = manager.getActiveStates()
        )

        val replacement = state(id = "A")
        repo.set(state = replacement)
        repo.removeAndSet(
            toRemove = previous,
            toSet = next
        )
        assertSame(
            expected = replacement,
            actual = repo.getContextState(context = "A")
        )
    }

    /** R37. Delayed removal of an old state must preserve its replacement. */
    @Test
    fun R37StaleRemovalKeepsTheReplacement() = runTest {
        val repo = InMemoryDefaultStatesManagerRepo<State>()
        val old = state(id = "A")
        val replacement = state(id = "A")
        repo.set(state = old)
        repo.set(state = replacement)
        repo.removeState(state = old)

        assertSame(
            expected = replacement,
            actual = repo.getContextState(context = "A")
        )

        repo.removeState(state = replacement)
        assertNull(actual = repo.getContextState(context = "A"))
    }

    /** A snapshot requested during a context move must see the completed move. */
    @Test
    fun inMemorySnapshotWaitsForContextMove() = runTest {
        val removed = CompletableDeferred<Unit>()
        val backing = mutableMapOf<Any, State>()
        val map = object : MutableMap<Any, State> by backing {
            /** Resume the waiting reader as soon as the old context disappears. */
            override fun remove(key: Any): State? {
                val previous = backing.remove(key = key)
                removed.complete(value = Unit)
                return previous
            }
        }
        val repo = InMemoryDefaultStatesManagerRepo(map = map)
        val old = state(id = "A")
        val next = state(id = "B")
        repo.set(state = old)

        val snapshot = async(context = Dispatchers.Unconfined) {
            removed.await()
            repo.getStates()
        }
        repo.removeAndSet(
            toRemove = old,
            toSet = next
        )

        assertEquals(
            expected = listOf(element = next),
            actual = snapshot.await()
        )
    }
}
