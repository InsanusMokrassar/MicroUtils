package dev.inmo.micro_utils.repos.cache

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.launchLoggingDropExceptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job

/** Exposes a way to discard cached data or refresh it from a source repository. */
interface InvalidatableRepo {
    /**
     * Discard cached entries or refresh them from the source. Leave the source data intact.
     *
     * Readable wrappers that reload a snapshot must fetch it before clearing the cache so a
     * failed source read preserves the previous entries. Write-only wrappers may clear the
     * cache immediately, even when their delegate supports a subsequent reload.
     */
    suspend fun invalidate()
}

/** Wait for [InvalidatableRepo.invalidate] to finish and return the same repository. Failures propagate. */
suspend fun <T : InvalidatableRepo> T.alsoInvalidate() = also {
    invalidate()
}

/**
 * Schedule [InvalidatableRepo.invalidate] in [scope] and return the repository immediately.
 * The coroutine logs failures. Reads can still observe the previous cache while it runs.
 */
fun <T : InvalidatableRepo> T.alsoInvalidateAsync(scope: CoroutineScope) = also {
    scope.launchLoggingDropExceptions {
        invalidate()
    }
}

/** Common name for cache wrappers that support [InvalidatableRepo.invalidate]. */
typealias CacheRepo = InvalidatableRepo
