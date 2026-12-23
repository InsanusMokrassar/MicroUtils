package dev.inmo.micro_utils.fsm.repos.common

import dev.inmo.kslog.common.TagLogger
import dev.inmo.kslog.common.i
import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.lockerStripe
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.fsm.common.State
import dev.inmo.micro_utils.fsm.common.managers.DefaultStatesManagerRepo
import dev.inmo.micro_utils.repos.*
import dev.inmo.micro_utils.repos.pagination.getAll
import dev.inmo.micro_utils.repos.unset

/**
 * Stores each state in [keyValueRepo] under its [State.context]. Single-context
 * calls share a lock stripe. Enumeration and transfers use the global lock. The delegate
 * must support concurrent calls for independent contexts. Direct access to the backing repository or
 * access through another wrapper does not share this lock.
 *
 * @param keyValueRepo Stores the current state for each context. Its keys must preserve
 * context equality and its values must compare equal to the states originally saved.
 */
class KeyValueBasedDefaultStatesManagerRepo<T : State>(
    private val keyValueRepo: KeyValueRepo<Any, T>
) : DefaultStatesManagerRepo<T> {
    /** Keeps lookups and enumeration from observing a move in progress through this wrapper. */
    private val locker = SmartKeyRWLocker<Int>()
    /** Records assignments by [set] and successful removals by [removeState]. */
    private val logger = TagLogger("KeyValueBasedDefaultStatesManagerRepo")
    /** Writes [state] under its context and logs the assignment while holding the context lock. */
    override suspend fun set(state: T) {
        locker.withWriteLock(key = state.context.lockerStripe()) {
            keyValueRepo.set(state.context, state)
            logger.i { "Set ${state.context} value to $state" }
        }
    }

    /** Reads the current owner under the context lock and unsets the key only if it still equals [state]. */
    override suspend fun removeState(state: T) {
        locker.withWriteLock(key = state.context.lockerStripe()) {
            if (keyValueRepo.get(state.context) == state) {
                keyValueRepo.unset(state.context)
                logger.i { "Unset $state" }
            }
        }
    }

    /**
     * Writes [toSet] first. For different contexts, checks whether [toRemove] still owns
     * the source key before unsetting it. The same context requires only one assignment.
     * The lock spans these calls, but a failure during cleanup can leave both keys stored.
     */
    override suspend fun removeAndSet(toRemove: T, toSet: T) {
        locker.withWriteLock {
            when {
                toRemove.context == toSet.context -> {
                    keyValueRepo.set(toSet.context, toSet)
                }
                else -> {
                    keyValueRepo.set(toSet.context, toSet)
                    if (keyValueRepo.get(k = toRemove.context) == toRemove) {
                        keyValueRepo.unset(toRemove.context)
                    }
                }
            }
        }
    }

    /** Pages through the backing keys and resolves each state under one read lock. */
    override suspend fun getStates(): List<T> = locker.withReadAcquire {
        keyValueRepo.getAll { keys(it) }.map { it.second }
    }
    /** Reads [context] under a read permit for its stripe. */
    override suspend fun getContextState(context: Any): T? = locker.withReadAcquire(key = context.lockerStripe()) {
        keyValueRepo.get(context)
    }

    /** Checks the backing key under a read permit for its stripe. */
    override suspend fun contains(context: Any): Boolean = locker.withReadAcquire(key = context.lockerStripe()) {
        keyValueRepo.contains(context)
    }
}
