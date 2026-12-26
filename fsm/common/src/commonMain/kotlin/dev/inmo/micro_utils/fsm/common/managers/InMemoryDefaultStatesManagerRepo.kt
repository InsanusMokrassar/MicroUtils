package dev.inmo.micro_utils.fsm.common.managers

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.fsm.common.State

/**
 * Keeps the current states in a map keyed by [State.context]. One [SmartRWLocker] guards
 * lookups, enumeration and mutations through this instance. A move holds the write lock
 * across both changes so readers see either the old or the new mapping.
 *
 * @param map Backing map used directly. Key initial states by their contexts and coordinate
 * all later access through this repository.
 */
class InMemoryDefaultStatesManagerRepo<T : State>(
    private val map: MutableMap<Any, T> = mutableMapOf()
) : DefaultStatesManagerRepo<T> {
    /** Guards all access to [map], including snapshot creation. */
    private val locker = SmartRWLocker()

    /** Replaces the entry for the state's context under the write lock. */
    override suspend fun set(state: T) = locker.withWriteLock {
        map[state.context] = state
    }

    /** Compare and remove [state] while the caller holds the write lock. */
    private fun removeStateWithoutLock(state: T) {
        if (map[state.context] == state) {
            map.remove(state.context)
        }
    }

    /** Checks the current owner and removes it under the same write lock. */
    override suspend fun removeState(state: T) = locker.withWriteLock {
        removeStateWithoutLock(state = state)
    }

    /** Remove [toRemove] if still current and store [toSet] under a single write lock. */
    override suspend fun removeAndSet(
        toRemove: T,
        toSet: T
    ) = locker.withWriteLock {
        removeStateWithoutLock(state = toRemove)
        map[toSet.context] = toSet
    }

    /** Copies the map values under a read lock. Later map changes leave the returned list intact. */
    override suspend fun getStates(): List<T> = locker.withReadAcquire {
        map.values.toList()
    }

    /** Looks up [context] under a read lock, returning `null` for an unoccupied context. */
    override suspend fun getContextState(context: Any): T? = locker.withReadAcquire {
        map[context]
    }

    /** Checks key membership directly under a read lock. */
    override suspend fun contains(context: Any): Boolean = locker.withReadAcquire {
        map.contains(context)
    }
}
