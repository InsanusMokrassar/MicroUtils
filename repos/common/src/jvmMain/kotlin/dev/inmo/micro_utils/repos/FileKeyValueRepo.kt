package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.common.Warning
import dev.inmo.micro_utils.common.filename
import dev.inmo.micro_utils.pagination.*
import dev.inmo.micro_utils.pagination.utils.paginate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.*

/** Checks only for the platform separator at the start of the path. */
private inline val String.isAbsolute
    get() = startsWith(File.separator)

/**
 * Exposes directory entries by name. Reads return live [File] paths and perform filesystem
 * operations on the caller's thread. Listings include subdirectories and treat a null listing as empty.
 *
 * @param folder Directory to list. Construction attempts to create it and any missing parents.
 */
class FileReadKeyValueRepo(
    private val folder: File
) : ReadKeyValueRepo<String, File> {
    init {
        folder.mkdirs()
    }

    /** Resolves [k] against the directory and returns the path if it exists, including a directory path. */
    override suspend fun get(k: String): File? {
        val file = File(folder, k)
        if (file.exists()) {
            return file
        }
        return null
    }

    /** Resolves the names in the requested [keys] page without opening the files. */
    override suspend fun values(pagination: Pagination, reversed: Boolean): PaginationResult<File> {
        return keys(pagination, reversed).changeResults {
            results.map { File(folder, it) }
        }
    }

    /** Sorts direct entry names lexicographically and applies [reversed] before selecting the page. */
    override suspend fun keys(pagination: Pagination, reversed: Boolean): PaginationResult<String> {
        return folder.list().orEmpty().sorted().paginate(pagination, reversed)
    }

    /**
     * Checks the absolute parent path of [v] and whether it is a regular file.
     *
     * @return A page over the single file name for a match, or an empty result for any other path.
     */
    override suspend fun keys(
        v: File,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<String> {
        if (v.absoluteFile.parentFile != folder.absoluteFile || !v.isFile) {
            return emptyPaginationResult(basePagination = pagination)
        }
        return listOf(element = v.name).paginate(with = pagination)
    }

    /** Tests existence using the same path resolution as [get]. */
    override suspend fun contains(key: String): Boolean {
        return File(folder, key).exists()
    }

    /** Indexes one unsorted directory listing by entry name, including file extensions. */
    override suspend fun getAll(): Map<String, File> = (folder.listFiles() ?.toList() ?: emptyList()).associateBy { it.filename.name }

    /** Counts direct entries, returning zero if the directory cannot be listed. */
    override suspend fun count(): Long = folder.list() ?.size ?.toLong() ?: 0L
}

/**
 * Copies sources into a directory and deletes entries by name. Treat keys as trusted file names.
 * The writer resolves them directly against [folder] without checking for parent path segments.
 *
 * With observation enabled, one watcher listens for changes to direct entries and closes when
 * its coroutine stops. Local deletions are tracked to suppress their matching watcher events.
 * Creating or modifying a file through [set] can also trigger separate watcher notifications.
 * On Android, file watching requires API 26 or later.
 *
 * @param folder Storage directory created along with missing parents if needed.
 * @param filesChangedProcessingScope Lifetime of the optional watcher. With `null`, only repository writes emit events.
 * @throws IllegalStateException If the directory cannot be created and the path does not exist.
 */
@Warning("Files watching will not correctly works on Android Platform with version of API lower than API 26")
class FileWriteKeyValueRepo(
    private val folder: File,
    filesChangedProcessingScope: CoroutineScope? = null
) : WriteKeyValueRepo<String, File> {
    /** Receives destination paths from [set] and optional filesystem events. */
    private val _onNewValue = MutableSharedFlow<Pair<String, File>>()
    /** Publishes the entry name and file for local writes and observed creations or modifications without replay. */
    override val onNewValue: Flow<Pair<String, File>> = _onNewValue.asSharedFlow()
    /** Receives successful local deletions and watcher deletions with no pending local match. */
    private val _onValueRemoved = MutableSharedFlow<String>()
    /** Publishes removed entry names to current subscribers. */
    override val onValueRemoved: Flow<String> = _onValueRemoved.asSharedFlow()

    /** Counts local deletions awaiting their filesystem events. Guard registration and deletion with the same lock. */
    private var localDeletes: MutableMap<String, Int>? = null

    init {
        if (!folder.mkdirs() && !folder.exists()) {
            error("Unable to create folder ${folder.absolutePath}")
        }
        filesChangedProcessingScope ?.let {
            it.launch {
                val watcher = FileSystems.getDefault().newWatchService()
                try {
                    val folderPath = folder.toPath()
                    synchronized(this@FileWriteKeyValueRepo) {
                        folderPath.register(watcher, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)
                        localDeletes = mutableMapOf()
                    }
                    while (isActive) {
                        val key = runInterruptible(context = Dispatchers.IO) {
                            watcher.take()
                        }

                        for (event in key.pollEvents()) {
                            val relativeFilePath = (event.context() as? Path) ?: continue
                            val file = folderPath.resolve(relativeFilePath).toFile()
                            val relativePath = relativeFilePath.toString()

                            when (event.kind()) {
                                ENTRY_CREATE, ENTRY_MODIFY -> {
                                    launch {
                                        _onNewValue.emit(relativePath to file)
                                    }
                                }
                                ENTRY_DELETE -> {
                                    val local = synchronized(this@FileWriteKeyValueRepo) {
                                        val pending = localDeletes ?: return@synchronized false
                                        val count = pending.remove(key = relativePath) ?: return@synchronized false
                                        if (count > 1) pending[relativePath] = count - 1
                                        true
                                    }
                                    if (!local) _onValueRemoved.emit(relativePath)
                                }
                            }
                        }

                        if (!key.reset()) break
                    }
                } finally {
                    synchronized(this@FileWriteKeyValueRepo) {
                        localDeletes = null
                    }
                    watcher.close()
                }
            }
        }
    }

    /**
     * Launches one copy per entry in the caller's context and waits for the jobs to finish.
     * Each copy overwrites the target unless the canonical paths coincide. An existing target
     * is reported even when the copy was skipped. The batch has no rollback or guaranteed event order.
     */
    override suspend fun set(toSet: Map<String, File>) {
        val scope = CoroutineScope(currentCoroutineContext())
        toSet.map { (filename, fileSource) ->
            scope.launch {
                val file = File(folder, filename)

                if (fileSource.canonicalFile != file.canonicalFile) {
                    fileSource.copyTo(file, overwrite = true)
                }
                if (!file.exists()) {
                    error("Can't create file $file with new content")
                }
                _onNewValue.emit(filename to file)
            }
        }.joinAll()
    }

    /**
     * Attempts non-recursive deletion in request order. Successful deletions are recorded for the watcher
     * under the same lock as the delete, then reported to [onValueRemoved]. Failed deletes emit nothing.
     */
    override suspend fun unset(toUnset: List<String>) {
        toUnset.forEach {
            val file = File(folder, it)
            synchronized(this) {
                if (!file.delete()) return@forEach
                localDeletes?.let { pending ->
                    pending[it] = (pending[it] ?: 0) + 1
                }
            }
            _onValueRemoved.emit(it)
        }
    }

    /** Calls [unset] with the names of regular files whose absolute parent matches the storage directory. */
    override suspend fun unsetWithValues(toUnset: List<File>) {
        val keys = toUnset.mapNotNull { v ->
            v.name.takeIf {
                v.absoluteFile.parentFile == folder.absoluteFile && v.isFile
            }
        }
        unset(keys)
    }
}

/**
 * Shares a directory between [FileReadKeyValueRepo] and [FileWriteKeyValueRepo]. Values are
 * paths to entries on disk. Supply trusted file names as keys because paths are resolved directly.
 *
 * @param folder Storage directory whose contents, including subdirectories, are subject to [clear].
 * @param filesChangedProcessingScope Optional scope for watching direct entries. Android requires API 26 or later.
 */
@Warning("Files watching will not correctly works on Android Platform with version of API lower than API 26")
@Suppress("DELEGATED_MEMBER_HIDES_SUPERTYPE_OVERRIDE")
class FileKeyValueRepo(
    private val folder: File,
    filesChangedProcessingScope: CoroutineScope? = null
) : KeyValueRepo<String, File>,
    WriteKeyValueRepo<String, File> by FileWriteKeyValueRepo(folder, filesChangedProcessingScope),
    ReadKeyValueRepo<String, File> by FileReadKeyValueRepo(folder) {
    /**
     * Lists the directory on [Dispatchers.IO] and deletes its contents, keeping the root directory.
     * Files go through [unset] for removal notifications. Subdirectories are deleted recursively
     * without explicit per-file events. Failed deletion results are ignored.
     */
    override suspend fun clear() {
        withContext(Dispatchers.IO) {
            folder.listFiles() ?.forEach { file ->
                if (file.isDirectory) {
                    file.deleteRecursively()
                } else {
                    unset(toUnset = listOf(element = file.name))
                }
            }
        }
    }
}
