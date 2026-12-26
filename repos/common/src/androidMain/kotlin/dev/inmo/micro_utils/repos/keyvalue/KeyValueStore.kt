package dev.inmo.micro_utils.repos.keyvalue

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.lockerStripe
import dev.inmo.micro_utils.coroutines.withBatchWrite
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.KeyValueRepo
import kotlinx.coroutines.flow.*

/** Process-wide store instances indexed solely by preference file name. */
private val cache = HashMap<String, KeyValueStore<*>>()

/**
 * Opens a [KeyValueStore] or reuses the instance cached under [name]. The cache key omits the context,
 * value type and [cacheValues] flag. Use a consistent value type for a name. The first creation selects
 * the context and whether the store keeps an in-memory copy of values. Concurrent callers with
 * the same name share one instance and its locks.
 */
fun <T : Any> Context.keyValueStore(
    name: String = "default",
    cacheValues: Boolean = false
): KeyValueRepo<String, T> {
    @Suppress("UNCHECKED_CAST")
    return synchronized(lock = cache) {
        cache.getOrPut(key = name) {
            KeyValueStore<T>(
                c = this,
                preferencesName = name,
                useCache = cacheValues,
            )
        } as KeyValueStore<T>
    }
}

/**
 * Stores non-null values in a private [SharedPreferences] file. Optional caching accelerates [get].
 * Other reads use the preference file's current in-memory contents. Change flows report writes made
 * through this instance, after releasing the write lock. Single-key requests use the same lock slot
 * for reads and writes. Multi-key writes and value-based changes hold an exclusive store lock.
 * Writes refresh any cached values before returning, even if listener delivery is delayed.
 *
 * @param c Context used to open the private preferences.
 * @param preferencesName Name of the preferences file dedicated to values of type [T].
 * @param useCache Whether to copy existing values and register a listener to refresh the copy.
 */
class KeyValueStore<T : Any> internal constructor (
    c: Context,
    preferencesName: String,
    useCache: Boolean = false
) : SharedPreferences.OnSharedPreferenceChangeListener, KeyValueRepo<String, T> {
    /** Coordinates operations on one preferences file without retaining each key. */
    private val locker = SmartKeyRWLocker<Int>()

    /** Preferences used for all writes and as the source for uncached reads. */
    private val sharedPreferences = c.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)

    /** Optional copy of non-null preference entries maintained by [onSharedPreferenceChanged]. */
    private val cachedData = if (useCache) {
        mutableMapOf<String, Any>()
    } else {
        null
    }

    /** Receives the original input pairs after [set] applies a preferences edit. */
    private val onNewValueChannel = MutableSharedFlow<Pair<String, T>>()
    /** Receives the keys reported by removal and clear operations. */
    private val _onValueRemovedFlow = MutableSharedFlow<String>()

    /** Reports values passed to [set], including replacements and unchanged assignments, without replay. */
    override val onNewValue: Flow<Pair<String, T>> = onNewValueChannel.asSharedFlow()
    /** Reports removal requests from [unset] and the keys collected by [unsetWithValues] or [clear]. */
    override val onValueRemoved: Flow<String> = _onValueRemovedFlow.asSharedFlow()

    init {
        cachedData ?.let {
            for ((key, value) in sharedPreferences.all) {
                if (value != null) {
                    cachedData[key] = value
                }
            }
            sharedPreferences.registerOnSharedPreferenceChangeListener(this)
        }
    }

    /**
     * Reads the current preferences under the cache monitor so a delayed, non-suspending listener
     * cannot overwrite a concurrent refresh with a stale snapshot. A null [keys] clears the copy.
     */
    private fun refreshCache(keys: Collection<String>?) {
        val data = cachedData ?: return
        synchronized(lock = data) {
            if (keys == null) {
                data.clear()
                return
            }

            val entries = sharedPreferences.all
            for (key in keys) {
                val value = entries[key]
                if (value == null) {
                    data.remove(key)
                } else {
                    data[key] = value
                }
            }
        }
    }

    /** Updates the copy after an external edit. Android may invoke this callback during an edit. */
    override fun onSharedPreferenceChanged(
        sp: SharedPreferences?,
        key: String?,
    ) {
        if (sp == null) return
        refreshCache(
            keys = key?.let {
                listOf(element = it)
            }
        )
    }

    /** Checks the optional cache first and falls back to the preferences, returning `null` for a missing key. */
    override suspend fun get(k: String): T? = locker.withReadAcquire(key = k.lockerStripe()) {
        val cached = cachedData?.let {
            synchronized(lock = it) {
                it[k]
            }
        }

        @Suppress("UNCHECKED_CAST")
        (cached ?: sharedPreferences.all[k]) as? T
    }

    /** Sorts entries by key and pages their values, reversing the key order first if requested. */
    override suspend fun values(pagination: Pagination, reversed: Boolean): PaginationResult<T> {
        return getAll().toSortedMap().values.toList().paginate(pagination, reversed)
    }

    /** Sorts preference keys lexicographically and reverses them before pagination when requested. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<String> = locker.withReadAcquire {
        sharedPreferences.all.keys.sorted().paginate(
            with = pagination,
            reversed = reversed,
        )
    }

    /** Filters entries by equality with [v], sorts matching keys and pages them in the requested direction. */
    override suspend fun keys(
        v: T,
        pagination: Pagination,
        reversed: Boolean,
    ): PaginationResult<String> = locker.withReadAcquire {
        sharedPreferences.all.mapNotNull { (k, value) ->
            if (value == v) k else null
        }.sorted().paginate(
            with = pagination,
            reversed = reversed,
        )
    }

    /** Checks [SharedPreferences] directly for the presence of [key]. */
    private fun containsWithoutLock(key: String): Boolean = sharedPreferences.contains(key)

    /** Checks [SharedPreferences] directly for the presence of [key]. */
    override suspend fun contains(key: String): Boolean = locker.withReadAcquire(key = key.lockerStripe()) {
        containsWithoutLock(key)
    }

    /** Copies non-null preference entries into a new map. The generic cast assumes all values have type [T]. */
    override suspend fun getAll(): Map<String, T> = locker.withReadAcquire {
        val resultMap = mutableMapOf<String, T>()
        for ((k, v) in sharedPreferences.all) {
            @Suppress("UNCHECKED_CAST")
            resultMap[k] = (v as? T) ?: continue
        }
        resultMap.toMap()
    }

    /** Counts all entries in the preferences file, independent of the optional cache. */
    override suspend fun count(): Long = locker.withReadAcquire {
        sharedPreferences.all.size.toLong()
    }

    /**
     * Applies a single edit for all entries and emits each original key-value pair. Supports `Int`, `Long`,
     * `Float`, `String`, `Boolean` and sets. Set elements are converted to strings before storage.
     *
     * @throws IllegalStateException if a value has an unsupported type.
     */
    override suspend fun set(toSet: Map<String, T>) {
        locker.withBatchWrite(keys = toSet.keys) {
            sharedPreferences.edit {
                for ((k, v) in toSet) {
                    when(v) {
                        is Int -> putInt(k, v)
                        is Long -> putLong(k, v)
                        is Float -> putFloat(k, v)
                        is String -> putString(k, v)
                        is Boolean -> putBoolean(k, v)
                        is Set<*> -> putStringSet(k, v.map { (it as? String) ?: it.toString() }.toSet())
                        else -> error(
                            "Currently supported only primitive types and set for SharedPreferences KeyValue repos"
                        )
                    }
                }
            }
            refreshCache(keys = toSet.keys)
        }

        for ((k, v) in toSet) {
            onNewValueChannel.emit(k to v)
        }
    }

    /** Removes keys in one edit and emits every requested key, including missing keys and duplicates. */
    override suspend fun unset(toUnset: List<String>) {
        val toUnsetDistinct = toUnset.distinct()
        val resultlyUnset = locker.withBatchWrite(keys = toUnset) {
            val exists = toUnsetDistinct.filter { containsWithoutLock(it) }
            sharedPreferences.edit {
                for (item in exists) {
                    remove(item)
                }
            }
            val stillExists = exists.filter { containsWithoutLock(it) }.toSet()
            val removed = exists - stillExists
            refreshCache(keys = toUnsetDistinct)
            removed
        }

        for (it in resultlyUnset) {
            _onValueRemovedFlow.emit(it)
        }
    }

    /** Scans the preferences for values in [toUnset], removes the matching keys in one edit and emits each key. */
    override suspend fun unsetWithValues(toUnset: List<T>) {
        val removed = locker.withWriteLock {
            val keys = sharedPreferences.all.mapNotNull {
                if (it.value in toUnset) it.key else null
            }
            sharedPreferences.edit {
                for (key in keys) {
                    remove(key)
                }
            }
            refreshCache(keys = keys)
            keys
        }

        for (key in removed) {
            _onValueRemovedFlow.emit(key)
        }
    }

    /**
     * Captures the sorted keys and commits the clear under the same lock. A successful commit
     * clears the cache and publishes removals after unlocking. Failed commits emit nothing.
     */
    override suspend fun clear() {
        val removed = locker.withWriteLock {
            val keys = sharedPreferences.all.keys.sorted()
            if (!sharedPreferences.edit().clear().commit()) return@withWriteLock emptyList()
            refreshCache(keys = null)
            keys
        }

        for (key in removed) {
            _onValueRemovedFlow.emit(key)
        }
    }

    /** Provides constructor-style access to the instances shared by [keyValueStore]. */
    companion object {
        /** Delegates to [keyValueStore]. The first call for [name] determines the [cacheValues] setting. */
        operator fun <T : Any> invoke(
            context: Context,
            name: String = "default",
            cacheValues: Boolean = false
        ) = context.keyValueStore<T>(name, cacheValues)
    }
}

/**
 * Returns the store that [keyValueStore] caches by preference file [name]. The [cacheValues] setting
 * applies only when the instance is first created.
 */
inline fun <T : Any> SharedPreferencesKeyValueRepo(
    context: Context,
    name: String = "default",
    cacheValues: Boolean = false
) = context.keyValueStore<T>(name, cacheValues)

/** Alternative name for the [SharedPreferences]-backed [KeyValueStore]. */
typealias KeyValueSPRepo<T> = KeyValueStore<T>
