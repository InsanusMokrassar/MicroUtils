@file:Suppress("DEPRECATION")

import dev.inmo.micro_utils.repos.DelegateBasedKeyValuesRepo
import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.KeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.ReadKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheReadKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalues.AutoRecacheWriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.full.FullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullReadKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullWriteKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullReadKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullWriteKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValuesRepoTests
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** Apply every KeyValues contract to combined caches and their separate read and write delegates. */
class KeyValuesCacheContractTests : CommonKeyValuesRepoTests() {
    /** Keep generated sequences within the size of the local cache. */
    override val testSequencesSize = 4

    /** Exercise replacement and ordering with short lists in this fixture. */
    override val testValuesPerKey = testSequencesSize

    /** Supply a fresh map for every cache and inherited test. */
    override val repoCreator: suspend () -> KeyValuesRepo<String, String> = {
        MapKeyValuesRepo()
    }

    /** Build each wrapper over the same source and local storage as its paired delegate. */
    private suspend fun CacheCases<KeyValuesRepo<String, String>, List<String>>.checkWrappers() {
        check(name = "KeyValuesCacheRepo") {
            KeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = scope,
            )
        }
        check(name = "ReadKeyValuesCacheRepo + KeyValuesCacheRepo") {
            val reader = ReadKeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                locker = locker,
            )
            val writer = KeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = scope,
                locker = locker,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedKeyValuesRepo,
            )
        }
        check(name = "FullKeyValuesCacheRepo") {
            FullKeyValuesCacheRepo(
                kvsRepo = source,
                kvCache = cache,
                scope = scope,
            )
        }
        check(name = "FullReadKeyValuesCacheRepo + FullWriteKeyValuesCacheRepo") {
            val reader = FullReadKeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                locker = locker,
            )
            val writer = FullWriteKeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = scope,
                locker = locker,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedKeyValuesRepo,
            )
        }
        check(name = "DirectFullKeyValuesCacheRepo") {
            DirectFullKeyValuesCacheRepo(
                kvsRepo = source,
                kvCache = cache,
                scope = scope,
            )
        }
        check(name = "DirectFullReadKeyValuesCacheRepo + DirectFullWriteKeyValuesCacheRepo") {
            val reader = DirectFullReadKeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                locker = locker,
            )
            val writer = DirectFullWriteKeyValuesCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = scope,
                locker = locker,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedKeyValuesRepo,
            )
        }
        check(name = "AutoRecacheKeyValuesRepo") {
            AutoRecacheKeyValuesRepo(
                kvsRepo = source,
                kvCache = cache,
                scope = scope,
            )
        }
        check(name = "AutoRecacheReadKeyValuesRepo + AutoRecacheWriteKeyValuesRepo") {
            val reader = AutoRecacheReadKeyValuesRepo(
                originalRepo = source,
                kvCache = cache,
                scope = scope,
            )
            val writer = AutoRecacheWriteKeyValuesRepo(
                originalRepo = source,
                scope = scope,
                fallback = reader.fallback,
                observeChanges = true,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedKeyValuesRepo,
            )
        }
    }

    /** Run each named case in an isolated child of the current test's background scope. */
    override suspend fun TestScope.runForEachRepo(test: suspend TestScope.(KeyValuesRepo<String, String>) -> Unit) {
        val cases = CacheCases<KeyValuesRepo<String, String>, List<String>>(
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
        CacheCases<KeyValuesRepo<String, String>, List<String>>(
            scope = this,
            source = repoCreator,
        ) { repo ->
            checkInvalidation(
                repo = repo,
                seed = {
                    set(toSet = mapOf(pair = "key" to listOf(element = "value")))
                },
                entries = {
                    getAll()
                },
            )
        }.checkWrappers()
    }
}
