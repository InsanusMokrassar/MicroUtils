package full

import dev.inmo.micro_utils.repos.KeyValuesRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.mappers.withMapper
import dev.inmo.micro_utils.repos.transforms.kv.asKeyValueRepo
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Check the complete list snapshots used to adapt list operations to KV assignments. */
class ListChangeTests {
    /** Repeated assignments, delayed collectors and immediate key recreation preserve every write. */
    @Test
    fun assignmentsSurviveDelayedCollection() = runTest {
        val sources = listOf<KeyValuesRepo<String, Int>>(
            MapKeyValuesRepo(),
            MapKeyValueRepo<String, List<Int>>().asKeyValuesRepo(),
            MapKeyValuesRepo<Int, String>().withMapper<String, Int, Int, String>(
                keyFromToTo = {
                    toInt()
                },
                valueFromToTo = {
                    toString()
                },
                keyToToFrom = {
                    toString()
                },
                valueToToFrom = {
                    toInt()
                },
            ),
        )

        for (source in sources) {
            val adapter = source.asKeyValueRepo()
            val assigned = mutableListOf<Pair<String, List<Int>>>()
            val removed = mutableListOf<String>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                adapter.onNewValue.toList(destination = assigned)
            }
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                adapter.onValueRemoved.toList(destination = removed)
            }

            val values = listOf(element = 1)
            val replacement = mapOf(pair = "1" to values + values)
            adapter.set(toSet = replacement)
            source.set(toSet = replacement)
            source.add(toAdd = mapOf(pair = "1" to listOf(element = 2)))
            source.remove(toRemove = mapOf(pair = "1" to listOf(element = 1)))
            source.remove(toRemove = mapOf(pair = "1" to listOf(element = 1)))
            adapter.unset(
                toUnset = listOf(
                    "1",
                    "1",
                    "2",
                )
            )
            source.set(toSet = replacement)
            testScheduler.runCurrent()

            assertEquals(
                expected = listOf(
                    "1" to values,
                    "1" to values,
                    "1" to (values + 2),
                    "1" to listOf(element = 2),
                    "1" to values,
                ),
                actual = assigned,
            )
            assertEquals(
                expected = listOf(element = "1"),
                actual = removed,
            )
        }
    }

    /** One completed mutation produces one independent snapshot of all affected keys. */
    @Test
    fun multipleKeysShareOneSnapshot() = runTest {
        val source = MapKeyValuesRepo<String, Int>()
        val changes = mutableListOf<Map<String, List<Int>?>>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            assertNotNull(actual = source.onListsChanged).toList(destination = changes)
        }
        val retained = listOf(element = 2)
        val initial = mapOf(
            "a" to listOf(
                1,
                1,
                2,
            ),
            "b" to listOf(element = 1),
        )
        source.set(toSet = initial)
        source.removeWithValue(v = 1)
        source.clearWithValue(v = 2)
        source.clear(k = "a")
        source.set(toSet = mapOf(pair = "missing" to emptyList()))
        testScheduler.runCurrent()

        assertEquals(
            expected = listOf(
                initial.mapValues {
                    it.value.distinct()
                },
                mapOf(
                    "a" to retained,
                    "b" to null,
                ),
                mapOf(pair = "a" to null),
            ),
            actual = changes,
        )
    }

    /** A source without snapshots keeps its old flows and receives only actual clears from unset. */
    @Test
    fun legacySourceClearsExistingKeysOnce() = runTest {
        val data = MapKeyValuesRepo<Int, Int>()
        val clears = mutableListOf<Int>()
        val legacy = object : KeyValuesRepo<Int, Int> by data {
            /** Force the fallback for sources that only report occurrences. */
            override val onListsChanged = null

            /** Opt out of the delegated projection of the underlying map's snapshots as well. */
            override val onListAssigned = null

            /** Include requests for missing keys so an unnecessary clear fails the test. */
            override suspend fun clear(k: Int) {
                clears.add(element = k)
                data.clear(k = k)
            }
        }
        val adapter = legacy.asKeyValueRepo()
        val assigned = mutableListOf<Pair<Int, List<Int>>>()
        val removed = mutableListOf<Int>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            adapter.onNewValue.toList(destination = assigned)
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            adapter.onValueRemoved.toList(destination = removed)
        }
        val values = listOf(element = 1)
        legacy.add(toAdd = mapOf(pair = 1 to values))
        testScheduler.runCurrent()
        adapter.unset(
            toUnset = listOf(
                1,
                1,
                2,
            )
        )
        testScheduler.runCurrent()

        assertEquals(
            expected = listOf(element = 1 to values),
            actual = assigned,
        )
        assertEquals(
            expected = listOf(element = 1),
            actual = clears,
        )
        assertEquals(
            expected = clears,
            actual = removed,
        )
    }
}
