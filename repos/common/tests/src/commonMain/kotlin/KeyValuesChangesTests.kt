package dev.inmo.micro_utils.repos.common.tests

import dev.inmo.micro_utils.repos.KeyValuesChanges
import dev.inmo.micro_utils.repos.WriteKeyValuesRepo
import dev.inmo.micro_utils.repos.add
import dev.inmo.micro_utils.repos.set
import kotlinx.coroutines.flow.Flow
import kotlin.test.assertEquals

/**
 * Exercises the optional whole-list notifications alongside the required clear stream.
 *
 * @param changes Supplies combined snapshots, separate assignments or neither.
 * @param writer Performs the changes observed by the subscribers.
 */
class KeyValuesChangesTests(
    private val changes: KeyValuesChanges<String, String>,
    private val writer: WriteKeyValuesRepo<String, String>
) {
    /** Always run the same writes, checking the exact event sequence for each supported flow. */
    private suspend fun <T> Flow<T>?.checkEvents(
        expected: List<T>,
        action: suspend () -> Unit
    ) {
        if (this == null) return action()
        assertEquals(
            expected = expected,
            actual = recordDuring(action = action)
        )
    }

    /** Repeated assignments remain observable. Only actual deletions produce null snapshots. */
    suspend fun reportsWholeListChangesWhenAvailable() {
        val repeated = listOf(
            "x",
            "x"
        )
        val stored = listOf(element = "x")
        val retained = listOf(element = "y")
        val initial = mapOf(pair = "first" to stored)
        val appended = mapOf(pair = "first" to stored + retained)
        val other = mapOf(pair = "second" to stored)

        changes.onListsChanged.checkEvents(
            expected = listOf(
                initial,
                initial,
                appended,
                other,
                mapOf(
                    "first" to retained,
                    "second" to null
                ),
                mapOf(pair = "first" to null)
            )
        ) {
            changes.onListAssigned.checkEvents(
                expected = listOf(
                    "first" to stored,
                    "first" to stored,
                    "first" to stored + retained,
                    "second" to stored,
                    "first" to retained
                )
            ) {
                writer.set(
                    k = "first",
                    v = repeated
                )
                writer.set(toSet = initial)
                writer.add(
                    k = "first",
                    v = repeated
                )
                writer.add(
                    k = "first",
                    v = repeated + retained + retained
                )
                writer.add(
                    k = "second",
                    v = repeated
                )
                writer.removeWithValue(v = "x")
                writer.removeWithValue(v = "x")

                val cleared = writer.onDataCleared.recordDuring {
                    writer.clear(k = "first")
                }
                assertEquals(
                    expected = listOf(element = "first"),
                    actual = cleared
                )
                writer.clear(k = "first")
                writer.set(
                    k = "missing",
                    v = emptyList()
                )
            }
        }
    }
}
