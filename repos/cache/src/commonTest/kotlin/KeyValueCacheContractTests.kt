@file:Suppress("DEPRECATION")

import dev.inmo.micro_utils.repos.DelegateBasedKeyValueRepo
import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.cache.KeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.ReadKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.cache.SimpleFullKVCache
import dev.inmo.micro_utils.repos.cache.fallback.keyvalue.AutoRecacheKeyValueRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalue.AutoRecacheReadKeyValueRepo
import dev.inmo.micro_utils.repos.cache.fallback.keyvalue.AutoRecacheWriteKeyValueRepo
import dev.inmo.micro_utils.repos.cache.full.FullCacheSnapshot
import dev.inmo.micro_utils.repos.cache.full.FullKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullReadKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.FullWriteKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullReadKeyValueCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullWriteKeyValueCacheRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValueRepoTests
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/** Apply every KeyValue contract to combined caches and their separate read and write delegates. */
class KeyValueCacheContractTests : CommonKeyValueRepoTests() {
    /** Keep generated sequences within the size of the local cache. */
    override val testSequencesSize = 4

    /** Supply a fresh map for every cache and inherited test. */
    override val repoCreator: suspend () -> KeyValueRepo<String, String> = {
        MapKeyValueRepo()
    }

    /** Build each wrapper over the same source and local storage as its paired delegate. */
    private suspend fun CacheCases<KeyValueRepo<String, String>, String>.checkWrappers() {
        check(name = "KeyValueCacheRepo") {
            KeyValueCacheRepo(
                kvRepo = source,
                kvCache = cache,
                scope = scope,
            )
        }
        check(name = "ReadKeyValueCacheRepo + KeyValueCacheRepo") {
            val reader = ReadKeyValueCacheRepo(
                parentRepo = source,
                kvCache = cache,
                locker = locker,
            )
            val writer = KeyValueCacheRepo(
                kvRepo = source,
                kvCache = cache,
                scope = scope,
                locker = locker,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedKeyValueRepo,
            )
        }
        check(name = "FullKeyValueCacheRepo") {
            FullKeyValueCacheRepo(
                kvRepo = source,
                kvCache = cache,
                scope = scope,
            )
        }
        check(name = "FullReadKeyValueCacheRepo + FullWriteKeyValueCacheRepo") {
            val reader = FullReadKeyValueCacheRepo(
                parentRepo = source,
                kvCache = cache,
                locker = locker,
            )
            val writer = FullWriteKeyValueCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = scope,
                locker = locker,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedKeyValueRepo,
            )
        }
        check(name = "DirectFullKeyValueCacheRepo") {
            DirectFullKeyValueCacheRepo(
                kvRepo = source,
                kvCache = cache,
                scope = scope,
            )
        }
        check(name = "DirectFullReadKeyValueCacheRepo + DirectFullWriteKeyValueCacheRepo") {
            val reader = DirectFullReadKeyValueCacheRepo(
                parentRepo = source,
                kvCache = cache,
                locker = locker,
            )
            val writer = DirectFullWriteKeyValueCacheRepo(
                parentRepo = source,
                kvCache = cache,
                scope = scope,
                locker = locker,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedKeyValueRepo,
            )
        }
        check(name = "AutoRecacheKeyValueRepo") {
            AutoRecacheKeyValueRepo(
                kvRepo = source,
                kvCache = cache,
                scope = scope,
                idGetter = {
                    it
                },
            )
        }
        check(name = "AutoRecacheReadKeyValueRepo + AutoRecacheWriteKeyValueRepo") {
            val reader = AutoRecacheReadKeyValueRepo(
                originalRepo = source,
                kvCache = cache,
                scope = scope,
                idGetter = {
                    it
                },
            )
            val writer = AutoRecacheWriteKeyValueRepo(
                originalRepo = source,
                scope = scope,
                fallback = reader.fallback,
            )
            pair(
                reader = reader,
                writer = writer,
                combine = ::DelegateBasedKeyValueRepo,
            )
        }
    }

    /** Run each named case in an isolated child of the current test's background scope. */
    override suspend fun TestScope.runForEachRepo(test: suspend TestScope.(KeyValueRepo<String, String>) -> Unit) {
        val cases = CacheCases<KeyValueRepo<String, String>, String>(
            scope = this,
            source = repoCreator,
        ) { repo ->
            test(repo)
        }
        cases.checkWrappers()
        cases.check(name = "SimpleKVCache") {
            cache
        }
        cases.check(name = "SimpleFullKVCache") {
            SimpleFullKVCache(kvParent = source)
        }
        cases.check(name = "FullCacheSnapshot") {
            FullCacheSnapshot(
                storage = source,
                locker = locker,
                load = source::getAll,
            )
        }
    }

    /** Every reader and writer discards stale entries without losing source data. */
    @Test
    fun invalidatesEmptyAndPopulatedCaches() = runTest {
        CacheCases<KeyValueRepo<String, String>, String>(
            scope = this,
            source = repoCreator,
        ) { repo ->
            checkInvalidation(
                repo = repo,
                seed = {
                    set(toSet = mapOf(pair = "key" to "value"))
                },
                entries = {
                    getAll()
                },
            )
        }.checkWrappers()
    }
}
