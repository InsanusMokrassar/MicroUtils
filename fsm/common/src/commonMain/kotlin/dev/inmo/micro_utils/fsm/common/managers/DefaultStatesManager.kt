package dev.inmo.micro_utils.fsm.common.managers

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.fsm.common.State
import dev.inmo.micro_utils.fsm.common.StatesManager
import kotlinx.coroutines.flow.*

/**
 * Stores the current state of each active chain for [DefaultStatesManager]. At most one
 * state can own a [State.context]. Lookups, membership checks and enumeration must agree
 * on that owner. The manager resolves conflicts and publishes events after the corresponding
 * repository operation completes.
 *
 * @param T State type whose equality determines whether a removal still applies.
 */
interface DefaultStatesManagerRepo<T : State> {
    /** Makes [state] the current owner of its context, replacing any previous owner. */
    suspend fun set(state: T)
    /**
     * Removes [state] only if it still equals the state stored for its context. Ignore
     * a missing context or a stale request for a state that has already been replaced.
     */
    suspend fun removeState(state: T)

    /**
     * Stores [toSet] at its context. If the contexts differ, remove the old entry only
     * when it still equals [toRemove]. A stale removal does not prevent the new assignment.
     * For the same context the result is a replacement.
     *
     * The default calls [removeState] and [set] separately. Implementations may override
     * this method to prevent readers from seeing an intermediate state.
     */
    suspend fun removeAndSet(toRemove: T, toSet: T) {
        removeState(toRemove)
        set(toSet)
    }
    /** Returns one current state per active context. No particular ordering is required. */
    suspend fun getStates(): List<T>

    /** Returns the current state for [context], or `null` if no chain owns it. */
    suspend fun getContextState(context: Any): T?

    /** Returns whether [context] has a current state. The default checks [getContextState]. */
    suspend fun contains(context: Any): Boolean = getContextState(context) != null
}

/**
 * @param repo This repo will be used as repository for storing states. All operations with this repo will happen BEFORE
 * any event will be sent to [onChainStateUpdated], [onStartChain] or [onEndChain]. By default, will be used
 * [InMemoryDefaultStatesManagerRepo] or you may create custom [DefaultStatesManagerRepo] and pass as [repo] parameter
 * @param onStartContextsConflictResolver Receive current [State] and the state passed with [startChain]. In case when
 * this callback will return true, currently placed on the [State.context] [State] will be replaced by new state
 * with [endChain] with current state
 * @param onUpdateContextsConflictResolver Receive old [State], new one and the state currently placed on new [State.context]
 * key. In case when this callback will returns true, the state placed on [State.context] of new will be replaced by
 * new state by using [endChain] with that state
 */
open class DefaultStatesManager<T : State>(
    protected val repo: DefaultStatesManagerRepo<T> = InMemoryDefaultStatesManagerRepo(),
    protected val onStartContextsConflictResolver: suspend (current: T, new: T) -> Boolean = { _, _ -> false },
    protected val onUpdateContextsConflictResolver: suspend (old: T, new: T, currentNew: T) -> Boolean = { _, _, _ -> false }
) : StatesManager<T> {
    protected val _onChainStateUpdated = MutableSharedFlow<Pair<T, T>>(0)
    override val onChainStateUpdated: Flow<Pair<T, T>> = _onChainStateUpdated.asSharedFlow()
    protected val _onStartChain = MutableSharedFlow<T>(0)
    override val onStartChain: Flow<T> = _onStartChain.asSharedFlow()
    protected val _onEndChain = MutableSharedFlow<T>(0)
    override val onEndChain: Flow<T> = _onEndChain.asSharedFlow()

    protected val internalLocker = SmartRWLocker()

    constructor(
        repo: DefaultStatesManagerRepo<T>,
        onContextsConflictResolver: suspend (old: T, new: T, currentNew: T) -> Boolean
    ) : this (
        repo,
        onUpdateContextsConflictResolver = onContextsConflictResolver
    )

    override suspend fun update(old: T, new: T) = internalLocker.withWriteLock {
        val stateByOldContext: T? = repo.getContextState(old.context)
        when {
            stateByOldContext != old -> return@withWriteLock
            old.context == new.context -> {
                repo.removeAndSet(old, new)
                _onChainStateUpdated.emit(old to new)
            }
            old.context != new.context -> {
                val stateOnNewOneContext = repo.getContextState(new.context)
                if (stateOnNewOneContext == null || onUpdateContextsConflictResolver(old, new, stateOnNewOneContext)) {
                    stateOnNewOneContext ?.let { endChainWithoutLock(it) }
                    repo.removeAndSet(old, new)
                    _onChainStateUpdated.emit(old to new)
                } else {
                    error(
                        "Unable to update state from $old to $new due to false answer from $onUpdateContextsConflictResolver and state on old context $stateOnNewOneContext"
                    )
                }
            }
        }
    }

    override suspend fun startChain(state: T) = internalLocker.withWriteLock {
        val stateOnContext = repo.getContextState(state.context)
        if (stateOnContext == null || onStartContextsConflictResolver(stateOnContext, state)) {
            stateOnContext ?.let {
                endChainWithoutLock(it)
            }
            repo.set(state)
            _onStartChain.emit(state)
        }
    }

    protected open suspend fun endChainWithoutLock(state: T) {
        if (repo.getContextState(state.context) == state) {
            repo.removeState(state)
            _onEndChain.emit(state)
        }
    }

    override suspend fun endChain(state: T) {
        internalLocker.withWriteLock {
            endChainWithoutLock(state)
        }
    }

    override suspend fun getActiveStates(): List<T> = internalLocker.withReadAcquire {
        repo.getStates()
    }

}
