package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.pagination.FirstPagePagination
import dev.inmo.micro_utils.pagination.Pagination
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Exercises real files within a private directory, including the optional filesystem observer. */
class FileKeyValueRepoTests {
    /** Clean up the repository and any neighboring files even after a failed assertion. */
    private fun inDirectory(block: suspend (File) -> Unit) = runBlocking {
        val root = createTempDirectory(prefix = "file-kv-").toFile()
        try {
            block(root.resolve(relative = "db"))
        } finally {
            root.deleteRecursively()
        }
    }

    /** R05. The file returned by get can be stored under its own key without losing data. */
    @Test
    fun R05SetPreservesItsOwnSource() = inDirectory { dir ->
        val repo = FileKeyValueRepo(folder = dir)
        dir.resolve(relative = "a").writeText(text = "original")
        val file = requireNotNull(value = repo.get(k = "a"))

        repo.set(toSet = mapOf(pair = "a" to file))

        assertEquals(
            expected = "original",
            actual = file.readText()
        )
    }

    /** R06. A common path prefix cannot select another file for deletion. */
    @Test
    fun R06UnsetOnlyAcceptsStoredFiles() = inDirectory { dir ->
        val repo = FileKeyValueRepo(folder = dir)
        val stored = dir.resolve(relative = "foo")
        val sibling = dir.parentFile.resolve(relative = "dbfoo")
        stored.writeText(text = "stored")
        sibling.writeText(text = "outside")

        repo.unsetWithValues(toUnset = listOf(element = sibling))
        assertTrue(actual = stored.exists())
        repo.unsetWithValues(toUnset = listOf(element = stored))
        assertFalse(actual = stored.exists())
        assertTrue(actual = sibling.exists())
    }

    /** R25. Reverse the sorted names before slicing the same page for keys and files. */
    @Test
    fun R25ReverseKeysAndFilesOnAnUnevenPage() = inDirectory { dir ->
        val repo = FileKeyValueRepo(folder = dir)
        for (i in 1..5) {
            dir.resolve(relative = i.toString()).writeText(text = "content")
        }
        val page = FirstPagePagination(size = 2)
        val names = repo.keys(
            pagination = page,
            reversed = true
        )
        val files = repo.values(
            pagination = page,
            reversed = true
        )

        assertEquals(
            expected = 0,
            actual = names.page
        )
        assertEquals(
            expected = listOf(
                "5",
                "4"
            ),
            actual = names.results
        )
        assertEquals(
            expected = names.results,
            actual = files.results.map {
                it.name
            }
        )
    }

    /** R30. Match file names, preserve the total on later pages and reject missing paths. */
    @Test
    fun R30FilteredKeysMatchDirectoryEntries() = inDirectory { dir ->
        val repo = FileKeyValueRepo(folder = dir)
        val stored = dir.resolve(relative = "file.txt")
        stored.writeText(text = "data")
        val page = FirstPagePagination(size = 1)

        assertEquals(
            expected = repo.keys(pagination = page),
            actual = repo.keys(
                v = stored,
                pagination = page
            )
        )
        val later = repo.keys(
            v = stored,
            pagination = Pagination(
                page = 1,
                size = 1
            ),
            reversed = true
        )
        assertTrue(actual = later.results.isEmpty())
        assertEquals(
            expected = 1L,
            actual = later.objectsNumber
        )
        val missing = repo.keys(
            v = dir.resolve(relative = "missing"),
            pagination = page
        )
        assertEquals(
            expected = 0L,
            actual = missing.objectsNumber
        )
        assertTrue(actual = missing.results.isEmpty())
    }

    /** R33. Clearing files also notifies subscribers when the OS observer is disabled. */
    @Test
    fun R33ClearPublishesEachRemoval() = inDirectory { dir ->
        val repo = FileKeyValueRepo(folder = dir)
        val keys = listOf(
            "a",
            "b"
        )
        keys.forEach {
            dir.resolve(relative = it).writeText(text = it)
        }
        val removed = mutableListOf<String>()
        val job = CoroutineScope(context = Dispatchers.Unconfined).launch {
            repo.onValueRemoved.toList(destination = removed)
        }
        try {
            repo.clear()
            repo.clear()
        } finally {
            job.cancelAndJoin()
        }

        assertEquals(
            expected = keys,
            actual = removed.sorted()
        )
    }

    /** R33. Use external deletions as barriers around both local operations and a later external deletion. */
    @Test
    fun R33WatcherReportsEachDeletionOnce() = inDirectory { dir ->
        val watcher = Job()
        val scope = CoroutineScope(context = watcher + Dispatchers.Unconfined)
        val repo = FileKeyValueRepo(
            folder = dir,
            filesChangedProcessingScope = scope
        )
        val events = Channel<String>(capacity = Channel.UNLIMITED)
        scope.launch {
            repo.onValueRemoved.collect {
                events.send(element = it)
            }
        }

        suspend fun drainUntilMarker(): List<String> {
            val marker = dir.resolve(relative = "marker")
            check(value = marker.createNewFile() && marker.delete())
            val keys = mutableListOf<String>()
            while (true) {
                val key = events.receive()
                if (key == marker.name) return keys
                keys.add(element = key)
            }
        }

        val target = dir.resolve(relative = "a")
        try {
            withTimeout(timeMillis = 5_000L) {
                assertTrue(actual = drainUntilMarker().isEmpty())
                target.writeText(text = "one")
                repo.clear()
                target.writeText(text = "two")
                repo.unset(toUnset = listOf(element = target.name))
                target.writeText(text = "three")
                assertTrue(actual = target.delete())
                assertEquals(
                    expected = List(size = 3) {
                        target.name
                    },
                    actual = drainUntilMarker()
                )
            }
        } finally {
            watcher.cancelAndJoin()
        }
        target.writeText(text = "after cancellation")
        val removed = mutableListOf<String>()
        val listener = CoroutineScope(context = Dispatchers.Unconfined).launch {
            repo.onValueRemoved.toList(destination = removed)
        }
        try {
            repo.clear()
        } finally {
            listener.cancelAndJoin()
        }
        assertEquals(
            expected = listOf(element = target.name),
            actual = removed
        )
    }

    /** R45. Wait for successive external changes and cancel while the watcher is waiting again. */
    @Test
    fun R45WatchReceivesChangesAndStopsOnCancellation() = inDirectory { dir ->
        val job = Job()
        val scope = CoroutineScope(context = job + Dispatchers.Unconfined)
        val repo = FileKeyValueRepo(
            folder = dir,
            filesChangedProcessingScope = scope
        )
        val external = dir.resolve(relative = "external")
        try {
            withTimeout(timeMillis = 5_000L) {
                val created = async(start = CoroutineStart.UNDISPATCHED) {
                    repo.onNewValue.first()
                }
                external.writeText(text = "new")
                assertEquals(
                    expected = "external" to external,
                    actual = created.await()
                )

                val deleted = async(start = CoroutineStart.UNDISPATCHED) {
                    repo.onValueRemoved.first()
                }
                assertTrue(actual = external.delete())
                assertEquals(
                    expected = "external",
                    actual = deleted.await()
                )
            }
        } finally {
            withTimeout(timeMillis = 5_000L) {
                job.cancelAndJoin()
            }
        }
    }
}
