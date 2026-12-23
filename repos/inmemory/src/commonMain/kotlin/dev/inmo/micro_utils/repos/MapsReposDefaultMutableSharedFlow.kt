package dev.inmo.micro_utils.repos

import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Creates a map repository event stream with no replay and space for up to [Int.MAX_VALUE]
 * buffered events while an active subscriber lags. Events emitted without subscribers are discarded.
 */
fun <T> MapsReposDefaultMutableSharedFlow() = MutableSharedFlow<T>(
    extraBufferCapacity = Int.MAX_VALUE
)