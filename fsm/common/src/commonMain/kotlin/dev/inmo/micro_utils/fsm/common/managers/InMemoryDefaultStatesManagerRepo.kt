package dev.inmo.micro_utils.fsm.common.managers

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.fsm.common.State

/**
 * Stores one state per context. Reads can overlap, while writes require exclusive access.
 *
 * @param map Backing storage. Access through a single repository instance to share the lock.
 */
class InMemoryDefaultStatesManagerRepo<T : State>(
    private val map: MutableMap<Any, T> = mutableMapOf()
) : DefaultStatesManagerRepo<T> {
    /** Guards all access to [map], including snapshot creation. */
    private val locker = SmartRWLocker()

    /** Store [state] as the current state for [State.context]. */
    override suspend fun set(state: T) = locker.withWriteLock {
        map[state.context] = state
    }

    /** Compare and remove [state] while the caller holds the write lock. */
    private fun removeStateWithoutLock(state: T) {
        if (map[state.context] == state) {
            map.remove(key = state.context)
        }
    }

    /** Ignore stale removal requests after a new state has occupied the same context. */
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

    /** Return a snapshot of the stored states. */
    override suspend fun getStates(): List<T> = locker.withReadAcquire {
        map.values.toList()
    }

    /** Return the current state for [context] or null for an inactive context. */
    override suspend fun getContextState(context: Any): T? = locker.withReadAcquire {
        map[context]
    }

    /** Return true when [context] has a stored state. */
    override suspend fun contains(context: Any): Boolean = locker.withReadAcquire {
        context in map
    }
}
