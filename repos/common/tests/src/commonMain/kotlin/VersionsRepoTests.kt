package dev.inmo.micro_utils.repos.common.tests

import dev.inmo.micro_utils.repos.versions.StandardVersionsRepo
import dev.inmo.micro_utils.repos.versions.StandardVersionsRepoProxy
import dev.inmo.micro_utils.repos.versions.VersionsRepo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

/** Shared migration and version storage contract for a fresh database or key-value store. */
abstract class VersionsRepoTests<T> : CommonRepoTests<StandardVersionsRepoProxy<T>>() {
    /** Bind the migration coordinator to the same storage used to verify completed steps. */
    protected open fun versions(proxy: StandardVersionsRepoProxy<T>): VersionsRepo<T> =
        StandardVersionsRepo(proxy = proxy)

    /** A missing record differs from zero. Overwriting it must leave other tables alone. */
    @Test
    fun versionsAreIndependentPerTable() = contract { proxy ->
        assertNull(actual = proxy.getTableVersion(tableName = "records"))
        proxy.updateTableVersion(
            tableName = "records",
            version = 0
        )
        assertEquals(
            expected = 0,
            actual = proxy.getTableVersion(tableName = "records")
        )
        proxy.updateTableVersion(
            tableName = "other",
            version = 3
        )
        proxy.updateTableVersion(
            tableName = "records",
            version = 2
        )

        assertEquals(
            expected = 2,
            actual = proxy.getTableVersion(tableName = "records")
        )
        assertEquals(
            expected = 3,
            actual = proxy.getTableVersion(tableName = "other")
        )
    }

    /** Create once, visit each step in order and ignore repeated and lower target versions. */
    @Test
    fun runsOnlyPendingMigrations() = contract { proxy ->
        val repo = versions(proxy = proxy)
        val calls = mutableListOf<String>()
        for (target in listOf(
            2,
            2,
            1,
            3
        )) {
            repo.setTableVersion(
                tableName = "records",
                version = target,
                onCreate = {
                    assertSame(
                        expected = proxy.database,
                        actual = this
                    )
                    calls.add(element = "create")
                },
                onUpdate = { from, to ->
                    assertSame(
                        expected = proxy.database,
                        actual = this
                    )
                    calls.add(element = "$from->$to")
                }
            )
        }

        assertEquals(
            expected = listOf(
                "create",
                "0->1",
                "1->2",
                "2->3"
            ),
            actual = calls
        )
        assertEquals(
            expected = 3,
            actual = proxy.getTableVersion(tableName = "records")
        )
    }

    /** A failed creation records no progress and prevents the first update. */
    @Test
    fun creationFailureLeavesNoVersion() = contract { proxy ->
        val failure = IllegalStateException("Creation failed")
        val thrown = assertFailsWith<IllegalStateException> {
            versions(proxy = proxy).setTableVersion(
                tableName = "records",
                version = 1,
                onCreate = {
                    throw failure
                },
                onUpdate = { _, _ ->
                    error(message = "Updated after a failed creation")
                }
            )
        }
        assertSame(
            expected = failure,
            actual = thrown
        )
        assertNull(actual = proxy.getTableVersion(tableName = "records"))
    }

    /** Reopen after a failure and retry from the last completed step without recreating the table. */
    @Test
    fun retriesOnlyUnfinishedSteps() = contract { proxy ->
        val failure = IllegalStateException("Migration failed")
        val thrown = assertFailsWith<IllegalStateException> {
            versions(proxy = proxy).setTableVersion(
                tableName = "records",
                version = 3,
                onUpdate = { _, to ->
                    if (to == 2) throw failure
                }
            )
        }
        assertSame(
            expected = failure,
            actual = thrown
        )
        assertEquals(
            expected = 1,
            actual = proxy.getTableVersion(tableName = "records")
        )

        val steps = mutableListOf<Int>()
        versions(proxy = proxy).setTableVersion(
            tableName = "records",
            version = 3,
            onCreate = {
                error(message = "Created the table twice")
            },
            onUpdate = { _, to ->
                steps.add(element = to)
            }
        )
        assertEquals(
            expected = listOf(
                2,
                3
            ),
            actual = steps
        )
        assertEquals(
            expected = 3,
            actual = proxy.getTableVersion(tableName = "records")
        )
    }
}
