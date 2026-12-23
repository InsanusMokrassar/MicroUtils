package dev.inmo.micro_utils.repos.cache

import dev.inmo.kslog.common.KSLog
import dev.inmo.micro_utils.coroutines.doSynchronously
import dev.inmo.micro_utils.coroutines.runCatchingLogging
import kotlinx.coroutines.CoroutineScope

/**
 * Block the current thread while [scope] runs invalidation. Pass any failure to [onFailure]
 * and return the same repository if the handler completes. The dispatcher must be able to
 * resume suspended work while the caller is blocked.
 */
fun <T : InvalidatableRepo> T.alsoInvalidateSync(
    scope: CoroutineScope,
    onFailure: suspend (Throwable) -> Unit = {},
) = also {
    scope.doSynchronously {
        runCatching {
            invalidate()
        }.onFailure {
            onFailure(it)
        }
    }
}

/**
 * Block until invalidation finishes using the default dispatcher. Return the repository
 * after success or after [onFailure] handles the failure.
 */
fun <T : InvalidatableRepo> T.alsoInvalidateSync(
    onFailure: suspend (Throwable) -> Unit = {},
) = also {
    doSynchronously {
        runCatching {
            invalidate()
        }.onFailure {
            onFailure(it)
        }
    }
}

/**
 * Block until [scope] finishes invalidation and return the repository. Log failures through
 * [logger] with [errorMessageBuilder] and propagate cancellation.
 */
fun <T : InvalidatableRepo> T.alsoInvalidateSyncLogging(
    scope: CoroutineScope,
    errorMessageBuilder: CoroutineScope.(Throwable) -> Any = { "Something web wrong" },
    logger: KSLog = KSLog,
) = also {
    scope.doSynchronously {
        runCatchingLogging(errorMessageBuilder, logger) {
            invalidate()
        }
    }
}

/**
 * Block for invalidation on the default dispatcher. Log failures through [logger] with
 * [errorMessageBuilder] and return the repository unless cancellation propagates.
 */
fun <T : InvalidatableRepo> T.alsoInvalidateSyncLogging(
    errorMessageBuilder: CoroutineScope.(Throwable) -> Any = { "Something web wrong" },
    logger: KSLog = KSLog,
) = also {
    doSynchronously {
        runCatchingLogging(errorMessageBuilder, logger) {
            invalidate()
        }
    }
}
