package full

import dev.inmo.micro_utils.repos.common.tests.VersionsRepoTests
import dev.inmo.micro_utils.repos.exposed.versions.ExposedStandardVersionsRepoProxy
import dev.inmo.micro_utils.repos.versions.StandardVersionsRepoProxy
import org.jetbrains.exposed.v1.jdbc.Database
import java.io.File
import kotlin.test.AfterTest

/** Check migration progress and failure recovery in a real SQLite version table. */
class ExposedVersionsRepoTests : VersionsRepoTests<Database>() {
    /** Path owned by this test case. */
    private val path = filename()

    /** Create a fresh table with no recorded versions. */
    override val repoCreator: suspend () -> StandardVersionsRepoProxy<Database> = {
        ExposedStandardVersionsRepoProxy(database = createDatabase(filename = path))
    }

    /** Release the file after the last transaction. */
    @AfterTest
    fun cleanUp() {
        File(path).delete()
    }
}
