package dev.inmo.micro_utils.repos.keyvalue

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.paginate
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.pagination.maxPagePagination
import kotlinx.coroutines.flow.*

/** Process-wide store instances indexed solely by preference file name. */
private val cache = HashMap<String, KeyValueStore<*>>()

/**
 * Opens a [KeyValueStore] or reuses the instance cached under [name]. The cache key omits the context,
 * value type and [cacheValues] flag. Use a consistent value type for a name. The first creation selects
 * the context and whether the store keeps an in-memory copy of values. Cache access is unsynchronized.
 */
fun <T : Any> Context.keyValueStore(
    name: String = "default",
    cacheValues: Boolean = false
): KeyValueRepo<String, T> {
    @Suppress("UNCHECKED_CAST")
    return cache.getOrPut(name) {
        KeyValueStore<T>(c = this, preferencesName = name, useCache = cacheValues)
    } as KeyValueStore<T>
}

/**
 * Stores non-null values in a private [SharedPreferences] file. Optional caching accelerates [get].
 * Other reads use the preference file's current in-memory contents. Change flows report writes made
 * through this instance. Preference listener callbacks only maintain the cache.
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

    /** Refreshes or evicts the cached entry for [key]. A null key invalidates the entire cache. */
    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        sp ?: return
        if (key == null) {
            cachedData?.clear()
            return
        }

        val value = sp.all[key]
        cachedData ?: return
        if (value != null) {
            cachedData[key] = value
        } else {
            cachedData.remove(key)
        }
    }

    /** Checks the optional cache first and falls back to the preferences, returning `null` for a missing key. */
    override suspend fun get(k: String): T? {
        @Suppress("UNCHECKED_CAST")
        return (cachedData ?. get(k) ?: sharedPreferences.all[k]) as? T
    }

    /** Sorts entries by key and pages their values, reversing the key order first if requested. */
    override suspend fun values(pagination: Pagination, reversed: Boolean): PaginationResult<T> {
        return getAll().toSortedMap().values.toList().paginate(pagination, reversed)
    }

    /** Sorts preference keys lexicographically and reverses them before pagination when requested. */
    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<String> {
        return sharedPreferences.all.keys.sorted().paginate(pagination, reversed)
    }

    /** Filters entries by equality with [v], sorts matching keys and pages them in the requested direction. */
    override suspend fun keys(v: T, pagination: Pagination, reversed: Boolean): PaginationResult<String> {
        return sharedPreferences.all.mapNotNull { (k, value) -> if (value == v) k else null }.sorted().paginate(
            pagination, reversed
        )
    }

    /** Checks [SharedPreferences] directly for the presence of [key]. */
    override suspend fun contains(key: String): Boolean = sharedPreferences.contains(key)

    /** Copies non-null preference entries into a new map. The generic cast assumes all values have type [T]. */
    override suspend fun getAll(): Map<String, T> {
        val resultMap = mutableMapOf<String, T>()
        for ((k, v) in sharedPreferences.all) {
            @Suppress("UNCHECKED_CAST")
            resultMap[k] = (v as? T) ?: continue
        }
        return resultMap.toMap()
    }

    /** Counts all entries in the preferences file, independent of the optional cache. */
    override suspend fun count(): Long = sharedPreferences.all.size.toLong()

    /**
     * Applies a single edit for all entries and emits each original key-value pair. Supports `Int`, `Long`,
     * `Float`, `String`, `Boolean` and sets. Set elements are converted to strings before storage.
     *
     * @throws IllegalStateException if a value has an unsupported type.
     */
    override suspend fun set(toSet: Map<String, T>) {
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
        for ((k, v) in toSet) {
            onNewValueChannel.emit(k to v)
        }
    }

    /** Removes keys in one edit and emits every requested key, including missing keys and duplicates. */
    override suspend fun unset(toUnset: List<String>) {
        sharedPreferences.edit {
            for (item in toUnset) {
                remove(item)
            }
        }
        for (it in toUnset) {
            _onValueRemovedFlow.emit(it)
        }
    }

    /** Scans the preferences for values in [toUnset], removes the matching keys in one edit and emits each key. */
    override suspend fun unsetWithValues(toUnset: List<T>) {
        val keysToRemove = sharedPreferences.all.mapNotNull { if (it.value in toUnset) it.key else null }
        sharedPreferences.edit {
            keysToRemove.map {
                remove(it)
            }
        }
        keysToRemove.forEach {
            _onValueRemovedFlow.emit(it)
        }
    }

    /**
     * Collects the current keys and commits a clear synchronously. On a successful commit, invalidates
     * the cache and emits each collected key. A failed commit produces no removal events.
     */
    override suspend fun clear() {
        val keys = mutableSetOf<String>()
        doWithPagination(maxPagePagination()) {
            keys(it).also {
                keys.addAll(it.results)
            }.nextPageIfNotEmpty()
        }
        val success = sharedPreferences.edit().apply {
            clear()
        }.commit()

        if (success) {
            cachedData?.clear()
            keys.forEach {
                _onValueRemovedFlow.emit(it)
            }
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
