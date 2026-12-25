import dev.inmo.micro_utils.coroutines.SmartRWLocker
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.cache.full.FullWriteKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullReadKeyValuesCacheRepo
import dev.inmo.micro_utils.repos.cache.full.direct.DirectFullWriteKeyValuesCacheRepo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/** A subscriber can read the mirrored lists even when a batch overflows the source's event buffer. */
@Suppress("DEPRECATION")
class WriteOnlyKeyValuesCacheTests {
    /** Start listening before the first write and read the cache from each notification. */
    private suspend fun <T> checkBatch(
        events: Flow<T>,
        expected: List<T>,
        readCache: suspend () -> Unit,
        write: suspend () -> Unit,
    ) = withTimeout(timeMillis = 1_000L) {
        val observed = async(start = CoroutineStart.UNDISPATCHED) {
            events.take(count = expected.size).onEach {
                readCache()
            }.toList()
        }
        write()
        assertEquals(
            expected = expected,
            actual = observed.await(),
        )
    }

    /** Both write-only delegates mirror changes while holding the same lock as the reader. */
    @Test
    fun subscriberCanReadDuringAddAndClearWithValue() = runTest {
        for (direct in listOf(true, false)) {
            val data = MapKeyValuesRepo<Int, Int>()
            val source = object : WriteKeyValuesRepo<Int, Int> by data {
                /** Allow just one queued addition behind the subscriber. */
                override val onNewValue = MutableSharedFlow<Pair<Int, Int>>(extraBufferCapacity = 1)

                /** Allow just one queued clear behind the subscriber. */
                override val onDataCleared = MutableSharedFlow<Int>(extraBufferCapacity = 1)

                /** Publish each new pair before returning control to the cache writer. */
                override suspend fun add(toAdd: Map<Int, List<Int>>) {
                    data.add(toAdd = toAdd)
                    toAdd.forEach { (key, values) ->
                        values.forEach {
                            onNewValue.emit(value = key to it)
                        }
                    }
                }

                /** Notify the subscriber of all matching keys before releasing the writer. */
                override suspend fun clearWithValue(v: Int) {
                    val keys = data.getAll().filterValues {
                        v in it
                    }.keys
                    data.clearWithValue(v = v)
                    keys.forEach {
                        onDataCleared.emit(value = it)
                    }
                }
            }
            val cache = MapKeyValueRepo<Int, List<Int>>()
            val locker = SmartRWLocker()
            val reader = DirectFullReadKeyValuesCacheRepo(
                parentRepo = data,
                kvCache = cache,
                locker = locker,
            )
            val writer = if (direct) {
                DirectFullWriteKeyValuesCacheRepo(
                    parentRepo = source,
                    kvCache = cache,
                    scope = backgroundScope,
                    locker = locker,
                )
            } else {
                FullWriteKeyValuesCacheRepo(
                    parentRepo = source,
                    kvCache = cache,
                    scope = backgroundScope,
                    locker = locker,
                )
            }

            val lists = (1..4).associateWith { key ->
                listOf(
                    7,
                    key,
                )
            }
            checkBatch(
                events = writer.onNewValue,
                expected = lists.flatMap { (key, values) ->
                    values.map {
                        key to it
                    }
                },
                readCache = {
                    assertEquals(
                        expected = lists,
                        actual = reader.getAll(),
                    )
                },
            ) {
                writer.add(toAdd = lists)
            }
            checkBatch(
                events = writer.onDataCleared,
                expected = lists.keys.toList(),
                readCache = {
                    assertEquals(
                        expected = emptyMap(),
                        actual = reader.getAll(),
                    )
                },
            ) {
                writer.clearWithValue(v = 7)
            }
        }
    }
}
