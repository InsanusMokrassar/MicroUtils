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

    /** Directories match by path. Only empty direct children can be removed by value. */
    @Test
    fun matchAndRemoveDirectDirectories() = inDirectory { dir ->
        val repo = FileKeyValueRepo(folder = dir)
        val empty = dir.resolve(relative = "empty")
        val parent = dir.resolve(relative = "parent")
        val nested = parent.resolve(relative = "nested")
        val sibling = dir.parentFile.resolve(relative = "sibling")
        check(value = empty.mkdir() && nested.mkdirs() && sibling.mkdir())
        val page = FirstPagePagination(size = 1)
        for (child in listOf(
            empty,
            parent
        )) {
            assertEquals(
                expected = listOf(element = child.name),
                actual = repo.keys(
                    v = child,
                    pagination = page
                ).results
            )
        }

        val unrelated = listOf(
            dir.resolve(relative = "."),
            dir.resolve(relative = ".."),
            nested,
            sibling
        )
        for (path in unrelated) {
            assertTrue(
                actual = repo.keys(
                    v = path,
                    pagination = page
                ).results.isEmpty()
            )
        }

        val removed = mutableListOf<String>()
        val listener = CoroutineScope(context = Dispatchers.Unconfined).launch {
            repo.onValueRemoved.toList(destination = removed)
        }
        try {
            repo.unsetWithValues(toUnset = unrelated + parent + empty + empty)
        } finally {
            listener.cancelAndJoin()
        }
        assertFalse(actual = empty.exists())
        assertTrue(actual = nested.isDirectory && sibling.isDirectory)
        assertEquals(
            expected = listOf(element = empty.name),
            actual = removed
        )
    }

    /** R33. Clearing a tree reports each direct entry once even when the OS observer is disabled. */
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
        val tree = dir.resolve(relative = "tree")
        check(value = tree.mkdir())
        tree.resolve(relative = "nested").writeText(text = "contents")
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

        assertFalse(actual = tree.exists())
        assertEquals(
            expected = keys + tree.name,
            actual = removed.sorted()
        )
    }

    /** R33. External markers separate overwrites, recursive clearing and actual file deletions. */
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
                val tree = dir.resolve(relative = "tree")
                check(value = tree.mkdir())
                tree.resolve(relative = "nested").writeText(text = "contents")
                repo.clear()
                assertEquals(
                    expected = listOf(element = tree.name),
                    actual = drainUntilMarker()
                )

                val source = dir.parentFile.resolve(relative = "source")
                source.writeText(text = "replacement")
                target.writeText(text = "one")
                repeat(times = 20) {
                    repo.set(
                        k = target.name,
                        v = source
                    )
                }
                assertEquals(
                    expected = emptyList(),
                    actual = drainUntilMarker()
                )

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

    /** Delay the watcher until a replacement and the following external deletion have both finished. */
    @Test
    fun delayedWatcherReportsOnlyTheFinalDeletion() = inDirectory { dir ->
        val watcher = Job()
        val scope = CoroutineScope(context = watcher + Dispatchers.Unconfined)
        val repo = FileKeyValueRepo(
            folder = dir,
            filesChangedProcessingScope = scope
        )
        val events = Channel<String>()
        scope.launch {
            repo.onValueRemoved.collect {
                events.send(element = it)
            }
        }

        fun mark(name: String) {
            val marker = dir.resolve(relative = name)
            check(value = marker.createNewFile() && marker.delete())
        }

        try {
            withTimeout(timeMillis = 5_000L) {
                // The first event suspends the subscriber and the second suspends the watcher.
                mark(name = "first")
                mark(name = "second")
                val source = dir.parentFile.resolve(relative = "source")
                source.writeText(text = "new")
                val target = dir.resolve(relative = "target")
                target.writeText(text = "old")
                repo.set(
                    k = target.name,
                    v = source
                )
                check(value = target.delete())
                mark(name = "last")

                assertEquals(
                    expected = listOf(
                        "first",
                        "second",
                        target.name,
                        "last"
                    ),
                    actual = List(size = 4) {
                        events.receive()
                    }
                )
            }
        } finally {
            watcher.cancelAndJoin()
        }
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
