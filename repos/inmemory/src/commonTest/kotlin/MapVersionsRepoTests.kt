package full

import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.common.tests.VersionsRepoTests
import dev.inmo.micro_utils.repos.versions.KeyValueBasedVersionsRepoProxy
import dev.inmo.micro_utils.repos.versions.StandardVersionsRepoProxy

/** Check migration progress with a fresh map and a distinct callback receiver. */
class MapVersionsRepoTests : VersionsRepoTests<Any>() {
    /** Persist each completed version using the key-value proxy. */
    override val repoCreator: suspend () -> StandardVersionsRepoProxy<Any> = {
        KeyValueBasedVersionsRepoProxy(
            keyValueStore = MapKeyValueRepo(),
            database = Any()
        )
    }
}
