import dev.inmo.micro_utils.repos.CRUDRepo
import dev.inmo.micro_utils.repos.DelegateBasedCRUDRepo
import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.cache.CRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.ReadCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.WriteCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.fallback.crud.AutoRecacheCRUDRepo
import dev.inmo.micro_utils.repos.cache.fallback.crud.AutoRecacheReadCRUDRepo
import dev.inmo.micro_utils.repos.cache.fallback.crud.AutoRecacheWriteCRUDRepo
import dev.inmo.micro_utils.repos.cache.full.FullCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullReadCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullCRUDCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullReadCRUDCacheRepo
import dev.inmo.micro_utils.repos.common.tests.CommonCRUDRepoTests
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** Apply every CRUD contract to combined caches and their separate read and write delegates. */
class CRUDCacheContractTests : CommonCRUDRepoTests() {
    /** Keep generated sequences within the size of the local cache. */
    override val testSequencesSize = 4

    /** Supply a fresh map for every cache and inherited test. */
    override val repoCreator: suspend () -> CRUDRepo<Registered, String, New> = {
        var nextId = 0
        MapCRUDRepo(
            updateCallback = { input, _, old ->
                old.copy(data = input.data)
            },
            createCallback = { input ->
                val id = (++nextId).toString()
                id to Registered(
                    id = id,
                    data = input.data,
                )
            },
        )
    }

    /** Build each wrapper over the same source and local storage as its paired delegate. */
    private suspend fun CacheCases<CRUDRepo<Registered, String, New>, Registered>.checkWrappers() {
        check(name = "CRUDCacheRepo") {
            CRUDCacheRepo(
                crudRepo = source,
                kvCache = cache,
                scope = scope,
                idGetter = Registered::id,
            )
        }
        check(name = "ReadCRUDCacheRepo + WriteCRUDCacheRepo") {
            val reader = ReadCRUDCacheRepo(
                parentRepo = source,
                kvCache = cache,
                locker = locker,
                idGetter = Registered::id,
            )
            val writer = WriteCRUDCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = scope,
                locker = locker,
                idGetter = Registered::id,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedCRUDRepo,
            )
        }
        check(name = "FullCRUDCacheRepo") {
            FullCRUDCacheRepo(
                crudRepo = source,
                kvCache = cache,
                scope = scope,
                idGetter = Registered::id,
            )
        }
        check(name = "FullReadCRUDCacheRepo + WriteCRUDCacheRepo") {
            val reader = FullReadCRUDCacheRepo(
                parentRepo = source,
                kvCache = cache,
                locker = locker,
                idGetter = Registered::id,
            )
            val writer = WriteCRUDCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = scope,
                locker = locker,
                idGetter = Registered::id,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedCRUDRepo,
            )
        }
        check(name = "DirectFullCRUDCacheRepo") {
            DirectFullCRUDCacheRepo(
                crudRepo = source,
                kvCache = cache,
                scope = scope,
                idGetter = Registered::id,
            )
        }
        check(name = "DirectFullReadCRUDCacheRepo + WriteCRUDCacheRepo") {
            val reader = DirectFullReadCRUDCacheRepo(
                parentRepo = source,
                kvCache = cache,
                locker = locker,
                idGetter = Registered::id,
            )
            val writer = WriteCRUDCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = scope,
                locker = locker,
                idGetter = Registered::id,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedCRUDRepo,
            )
        }
        check(name = "AutoRecacheCRUDRepo") {
            AutoRecacheCRUDRepo(
                originalRepo = source,
                kvCache = cache,
                scope = scope,
                idGetter = Registered::id,
            )
        }
        check(name = "AutoRecacheReadCRUDRepo + AutoRecacheWriteCRUDRepo") {
            val reader = AutoRecacheReadCRUDRepo(
                originalRepo = source,
                kvCache = cache,
                scope = scope,
                idGetter = Registered::id,
            )
            val writer = AutoRecacheWriteCRUDRepo(
                originalRepo = source,
                scope = scope,
                fallback = reader.fallback,
                idGetter = Registered::id,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedCRUDRepo,
            )
        }
    }

    /** Run each named case in an isolated child of the current test's background scope. */
    override suspend fun TestScope.runForEachRepo(test: suspend TestScope.(CRUDRepo<Registered, String, New>) -> Unit) {
        val cases = CacheCases<CRUDRepo<Registered, String, New>, Registered>(
            scope = this,
            source = repoCreator,
        ) { repo ->
            test(repo)
        }
        cases.checkWrappers()
    }

    /** Every reader and writer discards stale entries without losing source data. */
    @Test
    fun invalidatesEmptyAndPopulatedCaches() = runTest {
        CacheCases<CRUDRepo<Registered, String, New>, Registered>(
            scope = this,
            source = repoCreator,
        ) { repo ->
            checkInvalidation(
                repo = repo,
                seed = {
                    create(values = listOf(element = New(data = "value")))
                },
                entries = {
                    getAll()
                },
            )
        }.checkWrappers()
    }
}
