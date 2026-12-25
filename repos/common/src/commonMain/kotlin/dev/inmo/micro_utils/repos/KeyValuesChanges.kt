package dev.inmo.micro_utils.repos

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transform

/**
 * Optional whole-list notifications for [WriteKeyValuesRepo] implementations.
 * Delegates can forward this stream alongside the individual pair events.
 */
interface KeyValuesChanges<Key, Value> {
    /**
     * Reports snapshots of the lists affected by a completed write, once per assigned key,
     * in write order. Each list contains distinct values in stored order. A null entry means
     * that the key was removed. Repeating an assignment produces an event. Appending only
     * existing values and removing a missing key produce none. If a write completes only in
     * part, report the committed changes. Treat the snapshots as read-only.
     *
     * The default null flow indicates a source without ordered snapshots. Sources that
     * already receive assignments and deletions separately can supply [onListAssigned].
     */
    val onListsChanged: Flow<Map<Key, List<Value>?>>?
        get() = null

    /**
     * Report each complete assigned list once, retaining equal assignments. A source with
     * separate KV streams can override this and forward deletions via [WriteKeyValuesRepo.onDataCleared].
     * If neither stream is available the adapter has to reread the list for every occurrence.
     */
    val onListAssigned: Flow<Pair<Key, List<Value>>>?
        get() = onListsChanged?.transform { lists ->
            for ((key, values) in lists) {
                if (values != null) emit(value = key to values)
            }
        }
}
