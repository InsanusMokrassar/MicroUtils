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

private inline val String.isAbsolute
    get() = startsWith(File.separator)

class FileReadKeyValueRepo(
    private val folder: File
) : ReadKeyValueRepo<String, File> {
    init {
        folder.mkdirs()
    }

    override suspend fun get(k: String): File? {
        val file = File(folder, k)
        if (file.exists()) {
            return file
        }
        return null
    }

    /** Resolve exactly the same names that [keys] returns for the requested page. */
    override suspend fun values(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<File> = keys(
        pagination = pagination,
        reversed = reversed
    ).changeResults {
        results.map {
            File(
                folder,
                it
            )
        }
    }

    /** Select a page from a single sorted directory listing in the requested direction. */
    override suspend fun keys(
        pagination: Pagination,
        reversed: Boolean
    ): PaginationResult<String> = folder.list().orEmpty().sorted().paginate(
        with = pagination,
        reversed = reversed
    )

    /** Only existing files directly under the repository directory have a matching file name. */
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

    override suspend fun contains(key: String): Boolean {
        return File(folder, key).exists()
    }

    override suspend fun getAll(): Map<String, File> = (folder.listFiles() ?.toList() ?: emptyList()).associateBy { it.filename.name }

    override suspend fun count(): Long = folder.list() ?.size ?.toLong() ?: 0L
}

/**
 * Watches [folder] with a single service until [filesChangedProcessingScope] is cancelled
 * or the directory becomes invalid. File watching requires Android API 26 or newer.
 */
@Warning("Files watching will not correctly works on Android Platform with version of API lower than API 26")
class FileWriteKeyValueRepo(
    private val folder: File,
    filesChangedProcessingScope: CoroutineScope? = null
) : WriteKeyValueRepo<String, File> {
    private val _onNewValue = MutableSharedFlow<Pair<String, File>>()
    override val onNewValue: Flow<Pair<String, File>> = _onNewValue.asSharedFlow()
    private val _onValueRemoved = MutableSharedFlow<String>()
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
                                    val local = synchronized(this@FileWriteKeyValueRepo) {
                                        val pending = localDeletes ?: return@synchronized false
                                        val count = pending.remove(key = relativePath) ?: return@synchronized false
                                        if (count > 1) pending[relativePath] = count - 1
                                        true
                                    }
                                    if (!local) _onValueRemoved.emit(value = relativePath)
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

    /** Copy each source to its key. Copying a file onto itself preserves the original contents. */
    override suspend fun set(toSet: Map<String, File>) {
        val scope = CoroutineScope(currentCoroutineContext())
        toSet.map { (filename, fileSource) ->
            scope.launch {
                val file = File(folder, filename)

                if (fileSource.canonicalFile != file.canonicalFile) {
                    fileSource.copyTo(
                        target = file,
                        overwrite = true
                    )
                }
                if (!file.exists()) {
                    error("Can't create file $file with new content")
                }
                _onNewValue.emit(filename to file)
            }
        }.joinAll()
    }

    /** Notify once per successful deletion, even when the observer is starting or has stopped. */
    override suspend fun unset(toUnset: List<String>) {
        toUnset.forEach { key ->
            val file = File(
                folder,
                key
            )
            synchronized(this) {
                if (!file.delete()) return@forEach
                localDeletes?.let {
                    it[key] = (it[key] ?: 0) + 1
                }
            }
            _onValueRemoved.emit(value = key)
        }
    }

    /** Only a file in [folder] can select a stored key for deletion. */
    override suspend fun unsetWithValues(toUnset: List<File>) {
        val keys = toUnset.mapNotNull { v ->
            v.name.takeIf {
                v.absoluteFile.parentFile == folder.absoluteFile && v.isFile
            }
        }
        unset(keys)
    }
}

@Warning("Files watching will not correctly works on Android Platform with version of API lower than API 26")
@Suppress("DELEGATED_MEMBER_HIDES_SUPERTYPE_OVERRIDE")
class FileKeyValueRepo(
    private val folder: File,
    filesChangedProcessingScope: CoroutineScope? = null
) : KeyValueRepo<String, File>,
    WriteKeyValueRepo<String, File> by FileWriteKeyValueRepo(folder, filesChangedProcessingScope),
    ReadKeyValueRepo<String, File> by FileReadKeyValueRepo(folder) {
    /** Emit the regular removal event for each stored file even without an external watcher. */
    override suspend fun clear() {
        withContext(context = Dispatchers.IO) {
            folder.listFiles()?.forEach { file ->
                if (file.isDirectory) {
                    file.deleteRecursively()
                } else {
                    unset(toUnset = listOf(element = file.name))
                }
            }
        }
    }
}
