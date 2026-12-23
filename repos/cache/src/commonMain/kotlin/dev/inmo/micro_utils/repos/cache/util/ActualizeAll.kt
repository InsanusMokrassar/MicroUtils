package dev.inmo.micro_utils.repos.cache.util

import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.repos.*
import kotlinx.serialization.Serializable
import kotlin.js.JsName
import kotlin.jvm.JvmName

/** Controls when [actualizeAll] clears the receiving cache relative to loading a source snapshot. */
@Serializable
sealed interface ActualizeAllClearMode {
    /** Clear before contacting the source. A load failure leaves the previous snapshot discarded. */
    @Serializable
    data object BeforeLoad : ActualizeAllClearMode
    /** Load first and clear just before writing, preserving existing entries if loading fails. */
    @Serializable
    data object BeforeSet : ActualizeAllClearMode
    /** Merge the loaded entries and retain unrelated keys, subject to the cache's eviction policy. */
    @Serializable
    data object Never : ActualizeAllClearMode
}

/** Clear this repository before calling [getAll], then store the returned map. */
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAllWithClearBeforeLoad(
    getAll: () -> Map<K, V>
) {
    clear()
    val newData = getAll()
    set(newData)
}

/** Call [getAll] first so a failed load leaves this repository untouched, then clear and replace its entries. */
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAllWithClearBeforeSet(
    getAll: () -> Map<K, V>
) {
    val newData = getAll()
    clear()
    set(newData)
}

/** Write the entries returned by [getAll] without explicitly removing unrelated keys. */
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAllWithoutClear(
    getAll: () -> Map<K, V>
) {
    val newData = getAll()
    set(newData)
}

/**
 * Hold [locker] separately for clearing and writing. Other readers can observe the empty cache
 * while [getAll] loads the replacement outside the lock.
 */
@JvmName("actualizeAllWithClearBeforeLoadWithLocker")
@JsName("actualizeAllWithClearBeforeLoadWithLocker")
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAllWithClearBeforeLoad(
    locker: SmartRWLocker,
    getAll: () -> Map<K, V>
) {
    locker.withWriteLock {
        clear()
    }

    val newData = getAll()
    locker.withWriteLock {
        set(newData)
    }
}

/** Run [getAll] outside [locker], then clear and write under a single write lock. */
@JvmName("actualizeAllWithClearBeforeSetWithLocker")
@JsName("actualizeAllWithClearBeforeSetWithLocker")
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAllWithClearBeforeSet(
    locker: SmartRWLocker,
    getAll: () -> Map<K, V>
) {
    val newData = getAll()
    locker.withWriteLock {
        clear()
        set(newData)
    }
}

/** Fetch entries outside [locker] and hold its write lock only while merging the result. */
@JvmName("actualizeAllWithoutClearWithLocker")
@JsName("actualizeAllWithoutClearWithLocker")
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAllWithoutClear(
    locker: SmartRWLocker,
    getAll: () -> Map<K, V>
) {
    val newData = getAll()
    locker.withWriteLock {
        set(newData)
    }
}

/** Clear before invoking [getAll]. When supplied, [locker] protects each mutation separately. */
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAllWithClearBeforeLoad(
    locker: SmartRWLocker? = null,
    getAll: () -> Map<K, V>
) {
    locker ?.let {
        actualizeAllWithClearBeforeLoad(locker = locker, getAll)
    } ?: actualizeAllWithClearBeforeLoad(getAll)
}

/** Load with [getAll] and replace the previous entries, optionally holding [locker] across both mutations. */
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAllWithClearBeforeSet(
    locker: SmartRWLocker? = null,
    getAll: () -> Map<K, V>
) {
    locker ?.let {
        actualizeAllWithClearBeforeSet(locker = locker, getAll)
    } ?: actualizeAllWithClearBeforeSet(getAll)
}

/** Merge [getAll] into the current entries, optionally serializing the write with [locker]. */
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAllWithoutClear(
    locker: SmartRWLocker? = null,
    getAll: () -> Map<K, V>
) {
    locker ?.let {
        actualizeAllWithoutClear(locker = locker, getAll)
    } ?: actualizeAllWithoutClear(getAll)
}

/**
 * Refresh this cache from [getAll]. By default a failed load preserves the previous cache.
 * [clearMode] determines when to clear, and [locker] protects mutations only. A failure during
 * the final write propagates without rolling back an earlier clear.
 */
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAll(
    locker: SmartRWLocker? = null,
    clearMode: ActualizeAllClearMode = ActualizeAllClearMode.BeforeSet,
    getAll: () -> Map<K, V>
) {
    when (clearMode) {
        ActualizeAllClearMode.BeforeLoad -> locker ?.let {
            actualizeAllWithClearBeforeLoad(locker = locker, getAll)
        } ?: actualizeAllWithClearBeforeLoad(getAll)
        ActualizeAllClearMode.BeforeSet -> locker ?.let {
            actualizeAllWithClearBeforeSet(locker = locker, getAll)
        } ?: actualizeAllWithClearBeforeSet(getAll)
        ActualizeAllClearMode.Never -> locker ?.let {
            actualizeAllWithoutClear(locker = locker, getAll)
        } ?: actualizeAllWithoutClear(getAll)
    }
}

/** Load all key-value pairs from [parentRepo] and store them according to [clearMode]. */
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAll(
    parentRepo: ReadKeyValueRepo<K, V>,
    locker: SmartRWLocker? = null,
    clearMode: ActualizeAllClearMode = ActualizeAllClearMode.BeforeSet,
) {
    actualizeAll(locker, clearMode) {
        parentRepo.getAll()
    }
}

/** Refresh this cache from [parentRepo], retaining list order and repeated values for each key. */
suspend inline fun <K, V> KeyValueRepo<K, List<V>>.actualizeAll(
    parentRepo: ReadKeyValuesRepo<K, V>,
    locker: SmartRWLocker? = null,
    clearMode: ActualizeAllClearMode = ActualizeAllClearMode.BeforeSet,
) {
    actualizeAll(locker, clearMode) {
        parentRepo.getAll()
    }
}

/** Use the ID-to-record map from [parentRepo] as the new cache contents, subject to [clearMode]. */
suspend inline fun <K, V> KeyValueRepo<K, V>.actualizeAll(
    parentRepo: ReadCRUDRepo<V, K>,
    locker: SmartRWLocker? = null,
    clearMode: ActualizeAllClearMode = ActualizeAllClearMode.BeforeSet,
) {
    actualizeAll(locker, clearMode) {
        parentRepo.getAll()
    }
}
