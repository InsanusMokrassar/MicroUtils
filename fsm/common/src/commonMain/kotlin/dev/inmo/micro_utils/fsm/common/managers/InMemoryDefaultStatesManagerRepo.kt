package dev.inmo.micro_utils.fsm.common.managers

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.fsm.common.State

/**
 * Simple [DefaultStatesManagerRepo] for [DefaultStatesManager] which will store data in [map] and use primitive
 * functionality
 */
class InMemoryDefaultStatesManagerRepo<T : State>(
    private val map: MutableMap<Any, T> = mutableMapOf()
) : DefaultStatesManagerRepo<T> {
    /** Guards all access to [map], including snapshot creation. */
    private val locker = SmartRWLocker()

    override suspend fun set(state: T) = locker.withWriteLock {
        map[state.context] = state
    }

    /** Compare and remove [state] while the caller holds the write lock. */
    private fun removeStateWithoutLock(state: T) {
        if (map[state.context] == state) {
            map.remove(state.context)
        }
    }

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

    override suspend fun getStates(): List<T> = locker.withReadAcquire {
        map.values.toList()
    }

    override suspend fun getContextState(context: Any): T? = locker.withReadAcquire {
        map[context]
    }

    override suspend fun contains(context: Any): Boolean = locker.withReadAcquire {
        map.contains(context)
    }
}
