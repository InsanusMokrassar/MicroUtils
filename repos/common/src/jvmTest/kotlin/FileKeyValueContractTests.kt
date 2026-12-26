package dev.inmo.micro_utils.repos

import dev.inmo.micro_utils.repos.common.tests.KeyValueRepoTests
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest

/** Apply the KV contract to real files, with the optional external watcher disabled. */
class FileKeyValueContractTests : KeyValueRepoTests<File>() {
    /** Keep input files outside the directory exposed by the repository. */
    private val root = createTempDirectory(prefix = "file-contract-").toFile()

    /** Stored values are the destination paths inside this directory. */
    private val folder = root.resolve(relative = "store")

    /** Exercise repeated real copies and deletions in a small directory. */
    override val testSequencesSize = 8

    /** Use a fresh storage directory per test. */
    override val repoCreator: suspend () -> KeyValueRepo<String, File> = {
        FileKeyValueRepo(folder = folder)
    }

    /** A write input is a live source file containing the requested text. */
    override fun value(text: String): File = root.resolve(relative = text).apply {
        writeText(text = text)
    }

    /** Copies return the stored file even if several keys share a source. */
    override fun stored(
        key: String,
        input: File
    ): File = folder.resolve(relative = key)

    /** Remove the input files and all stored copies after each test. */
    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }
}
