package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.common.Warning
import dev.inmo.micro_utils.common.filename
import dev.inmo.micro_utils.coroutines.SmartKeyRWLocker
import dev.inmo.micro_utils.coroutines.lockerStripe
import dev.inmo.micro_utils.coroutines.withReadAcquire
import dev.inmo.micro_utils.coroutines.withWriteLock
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

/** Matches existing direct entries by path, excluding the directory itself and its parent. */
private fun File.isDirectEntryOf(folder: File): Boolean =
    name != "." && name != ".." && absoluteFile.parentFile == folder.absoluteFile && exists()

/**
 * Exposes directory entries by name. Reads return live [File] paths and perform filesystem
 * operations on the caller's thread. Listings include subdirectories and treat a null listing as empty.
 *
 * @param locker Coordinates path lookups and directory listings with the paired writer.
 * @param folder Directory to list. Construction attempts to create it and any missing parents.
 */
class FileReadKeyValueRepo internal constructor(
    private val folder: File,
    private val locker: SmartKeyRWLocker<Int>
) : ReadKeyValueRepo<String, File> {
    /** Creates an independent reader. [FileKeyValueRepo] shares a lock between its two delegates. */
    constructor(folder: File) : this(
        folder = folder,
        locker = SmartKeyRWLocker()
    )

    init {
        folder.mkdirs()
    }

    /** Resolves [k] against the directory and returns the path if it exists, including a directory path. */
    override suspend fun get(k: String): File? = locker.withReadAcquire(key = k.lockerStripe()) {
        File(
            folder,
            k
        ).takeIf {
            it.exists()
        }
    }

    /** Resolves the names in the requested [keys] page without opening the files. */
    override suspend fun values(pagination: Pagination, reversed: Boolean): PaginationResult<File> {
        return keys(pagination, reversed).changeResults {
            results.map { File(folder, it) }
        }
    }

    /** Lists and sorts a stable directory under one global read permit before paging. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<String> {
        return locker.withReadAcquire {
            folder.list().orEmpty().sorted().paginate(
                with = pagination,
                reversed = reversed
            )
        }
    }

    /**
     * Matches [v] against direct entries, including subdirectories.
     *
     * @return A page over the matching entry name, or an empty result for any other path.
     */
    override suspend fun keys(
        v: File,
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<String> = locker.withReadAcquire(key = v.name.lockerStripe()) {
        if (!v.isDirectEntryOf(folder = folder)) {
            emptyPaginationResult(basePagination = pagination)
        } else {
            listOf(element = v.name).paginate(with = pagination)
        }
    }

    /** Tests existence using the same path resolution as [get]. */
    override suspend fun contains(key: String): Boolean = locker.withReadAcquire(key = key.lockerStripe()) {
        File(
            folder,
            key
        ).exists()
    }

    /** Indexes one unsorted directory listing by entry name, including file extensions. */
    override suspend fun getAll(): Map<String, File> = locker.withReadAcquire {
        folder.listFiles().orEmpty().associateBy {
            it.filename.name
        }
    }

    /** Counts direct entries, returning zero if the directory cannot be listed. */
    override suspend fun count(): Long = locker.withReadAcquire {
        folder.list() ?.size ?.toLong() ?: 0L
    }
}

/**
 * Copies sources into a directory and deletes entries by name. Treat keys as trusted file names.
 * The writer resolves them directly against [folder] without checking for parent path segments.
 *
 * With observation enabled, one watcher listens for changes to direct entries and closes when
 * its coroutine stops. Local deletions are tracked to suppress their matching watcher events.
 * Other deletions are reported only if the path is still absent after pending writes finish.
 * A rapid external deletion and recreation can therefore appear as a replacement.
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
    /** Protects direct child names. Copies between entries and directory-wide operations lock all names. */
    internal val locker = SmartKeyRWLocker<Int>()

    /** Receives destination paths from [set] and optional filesystem events. */
    private val _onNewValue = MutableSharedFlow<Pair<String, File>>()
    /** Publishes the entry name and file for local writes and observed creations or modifications without replay. */
    override val onNewValue: Flow<Pair<String, File>> = _onNewValue.asSharedFlow()
    /** Receives successful local deletions and watcher deletions with no pending local match. */
    private val _onValueRemoved = MutableSharedFlow<String>()
    /** Publishes removed entry names to current subscribers. */
    override val onValueRemoved: Flow<String> = _onValueRemoved.asSharedFlow()

    /** Counts pending watcher events from explicit deletions and the unlink step of successful replacements. */
    private var localDeletes: MutableMap<String, Int>? = null

    /** Registers one deletion before releasing the entry lock. Writers on other keys share the counters. */
    private fun recordLocalDelete(name: String) = synchronized(this) {
        val pending = localDeletes ?: return@synchronized
        pending[name] = (pending[name] ?: 0) + 1
    }

    /** Matches one event after the writer has finished, even if another write already removed the path. */
    private fun consumeLocalDelete(name: String): Boolean = synchronized(this) {
        val pending = localDeletes ?: return@synchronized false
        val count = pending.remove(key = name) ?: return@synchronized false
        if (count > 1) pending[name] = count - 1
        true
    }

    init {
        if (!folder.mkdirs() && !folder.exists()) {
            error("Unable to create folder ${folder.absolutePath}")
        }
        filesChangedProcessingScope ?.let {
            it.launch {
                val watcher = FileSystems.getDefault().newWatchService()
                try {
                    val folderPath = folder.toPath()
                    locker.withWriteLock {
                        folderPath.register(
                            watcher,
                            ENTRY_CREATE,
                            ENTRY_MODIFY,
                            ENTRY_DELETE
                        )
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
                                    val removed = locker.withReadAcquire(key = relativePath.lockerStripe()) {
                                        !consumeLocalDelete(name = relativePath) && !file.exists()
                                    }
                                    if (removed) _onValueRemoved.emit(value = relativePath)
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
     * Starts one copy per entry. Independent names can proceed together. A source inside
     * this directory takes the global lock so another copy cannot replace it while in use.
     * A successful overwrite accounts for the deletion performed by [File.copyTo].
     * A successful copy or a self-assignment emits its path after releasing the lock.
     */
    override suspend fun set(toSet: Map<String, File>) = coroutineScope {
        toSet.forEach { (name, source) ->
            launch {
                val file = File(
                    folder,
                    name
                )
                val from = source.canonicalFile
                val copy = {
                    if (from != file.canonicalFile) {
                        val replacing = file.exists()
                        source.copyTo(
                            target = file,
                            overwrite = true
                        )
                        if (replacing) recordLocalDelete(name = name)
                    }
                    check(value = file.exists()) {
                        "Can't create file $file with new content"
                    }
                }
                if (from.startsWith(other = folder.canonicalFile)) {
                    locker.withWriteLock(action = copy)
                } else {
                    locker.withWriteLock(
                        key = name.lockerStripe(),
                        action = copy
                    )
                }
                _onNewValue.emit(value = name to file)
            }
        }
    }

    /** Records successful deletions under the caller's entry or directory write lock. */
    private fun deleteEntry(file: File): Boolean {
        if (!file.delete()) return false
        recordLocalDelete(name = file.name)
        return true
    }

    /** Serializes each deletion with copies to that name. Only successful deletions emit. */
    override suspend fun unset(toUnset: List<String>) {
        toUnset.forEach { name ->
            val deleted = locker.withWriteLock(key = name.lockerStripe()) {
                deleteEntry(
                    file = File(
                        folder,
                        name
                    )
                )
            }
            if (deleted) _onValueRemoved.emit(value = name)
        }
    }

    /** Deletes direct entries under their write locks. Non-empty directories remain intact. */
    override suspend fun unsetWithValues(toUnset: List<File>) {
        toUnset.forEach { file ->
            val deleted = locker.withWriteLock(key = file.name.lockerStripe()) {
                file.isDirectEntryOf(folder = folder) && deleteEntry(file = file)
            }
            if (deleted) _onValueRemoved.emit(value = file.name)
        }
    }

    /** Clears subtrees under the global lock and accounts for each direct deletion in the watcher. */
    internal suspend fun clearDirectory() {
        locker.withWriteLock {
            folder.listFiles().orEmpty().mapNotNull { file ->
                if (file.isDirectory) {
                    file.listFiles().orEmpty().forEach {
                        it.deleteRecursively()
                    }
                }
                file.name.takeIf {
                    deleteEntry(file = file)
                }
            }
        }.forEach {
            _onValueRemoved.emit(value = it)
        }
    }
}

/**
 * Shares one lock between the reader and writer for a directory. Use trusted direct file
 * names. Returned paths remain live. Direct filesystem access, aliases and other repository
 * instances are outside this instance's lock.
 *
 * @param folder Storage directory whose contents, including subdirectories, are subject to [clear].
 * @param writer Delegate that owns the lock and the optional watcher.
 */
@Warning("Files watching will not correctly works on Android Platform with version of API lower than API 26")
@Suppress("DELEGATED_MEMBER_HIDES_SUPERTYPE_OVERRIDE")
class FileKeyValueRepo private constructor(
    folder: File,
    private val writer: FileWriteKeyValueRepo
) : KeyValueRepo<String, File>,
    WriteKeyValueRepo<String, File> by writer,
    ReadKeyValueRepo<String, File> by FileReadKeyValueRepo(
        folder = folder,
        locker = writer.locker
    ) {
    /**
     * @param folder Directory shared between the delegates.
     * @param filesChangedProcessingScope Lifetime of the optional watcher. Android requires API 26 or later.
     */
    constructor(
        folder: File,
        filesChangedProcessingScope: CoroutineScope? = null
    ) : this(
        folder = folder,
        writer = FileWriteKeyValueRepo(
            folder = folder,
            filesChangedProcessingScope = filesChangedProcessingScope
        )
    )

    /** Recursively removes children on [Dispatchers.IO] and reports each removed direct entry after unlocking. */
    override suspend fun clear() = withContext(context = Dispatchers.IO) {
        writer.clearDirectory()
    }
}
