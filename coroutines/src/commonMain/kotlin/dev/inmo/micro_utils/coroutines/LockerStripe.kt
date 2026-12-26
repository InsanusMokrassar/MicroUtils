package dev.inmo.micro_utils.coroutines

import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * Maps a stable hash code to a lock stripe without retaining the key in [SmartKeyRWLocker].
 * Different keys can share a stripe. Use the same bound for all accesses through one locker.
 *
 * @param maxExcluding Number of stripes. [withBatchWrite] uses the default of 256.
 * @return A stripe in `0 until maxExcluding`, including for negative hash codes.
 * @throws IllegalArgumentException If [maxExcluding] is not positive.
 */
fun Any?.lockerStripe(maxExcluding: Int = 256): Int {
    require(maxExcluding > 0) {
        "maxExcluding must be positive"
    }
    return hashCode().mod(other = maxExcluding)
}

/**
 * Serializes a single key with other users of [lockerStripe] and takes one global write
 * lock for other batches. A batch never waits for a second key while holding the first.
 *
 * @param keys Keys covered by this operation, including any repeated occurrences.
 * @param action Performs the batch without reacquiring this locker.
 * @return The result of [action]. The lock is also released on failure or cancellation.
 */
@OptIn(ExperimentalContracts::class)
suspend inline fun <R> SmartKeyRWLocker<Int>.withBatchWrite(
    keys: Collection<*>,
    action: () -> R
): R {
    contract {
        callsInPlace(action, InvocationKind.EXACTLY_ONCE)
    }

    return if (keys.size == 1) {
        withWriteLock(
            key = keys.first().lockerStripe(),
            action = action
        )
    } else {
        withWriteLock(action = action)
    }
}
