package full

import dev.inmo.micro_utils.repos.KeyValueRepo
import dev.inmo.micro_utils.repos.common.tests.CommonKeyValueRepoTests
import dev.inmo.micro_utils.repos.exposed.initTable
import dev.inmo.micro_utils.repos.exposed.keyvalue.AbstractExposedKeyValueRepo
import dev.inmo.micro_utils.repos.exposed.keyvalue.ExposedKeyValueRepo
import dev.inmo.micro_utils.repos.mappers.withMapper
import dev.inmo.micro_utils.repos.transforms.kvs.asKeyValuesRepo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.jdbc.Database
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ExposedKeyValueRepoTests : CommonKeyValueRepoTests() {
    class Repo(override val database: Database) : AbstractExposedKeyValueRepo<String, String>(database) {
        override val keyColumn = text("_id")
        val dataColumn = text("data")

        override val primaryKey: PrimaryKey = PrimaryKey(keyColumn)

        override val ResultRow.asKey: String
            get() = get(keyColumn)
        override val selectByValue: (String) -> Op<Boolean> = { dataColumn.eq(it) }
        override val ResultRow.asObject: String
            get() = get(dataColumn)
        override val selectById: (String) -> Op<Boolean> = { keyColumn.eq(it) }

        init {
            initTable()
        }

        override fun update(k: String, v: String, it: UpdateBuilder<Int>) {
            it[keyColumn] = k
            it[dataColumn] = v
        }

        override fun insertKey(k: String, v: String, it: UpdateBuilder<Int>) {
            it[keyColumn] = k
        }
    }
    val filename = filename()
    var database: Database? = null
    @BeforeTest
    fun beforeTest() {
        database = createDatabase(filename)
    }
    @AfterTest
    fun afterTest() {
        database = null
        File(filename).delete()
    }

    override val repoCreator: suspend () -> KeyValueRepo<String, String> = { Repo(database!!) }

    /** Clearing more keys than fit in the source buffer must allow a collector to append to another key. */
    @Test
    fun clearSubscriberCanWriteThroughTheSameAdapter() = runTest {
        val source = ExposedKeyValueRepo(
            database = requireNotNull(value = database),
            keyColumnAllocator = {
                integer(name = "key")
            },
            valueColumnAllocator = {
                text(name = "items")
            },
            tableName = "lists",
            flowsExtraBufferCapacity = 1,
        ).withMapper<Int, List<Int>, Int, String>(
            valueFromToTo = {
                joinToString(separator = ",")
            },
            valueToToFrom = {
                split(",").map(String::toInt)
            },
        )
        val keys = (1..4).toList()
        source.set(
            toSet = keys.associateWith {
                listOf(element = 7)
            },
        )
        val lists = source.asKeyValuesRepo()

        withTimeout(timeMillis = 1_000L) {
            val listener = launch(start = CoroutineStart.UNDISPATCHED) {
                lists.onDataCleared.take(count = keys.size).collect { key ->
                    lists.add(toAdd = mapOf(pair = 100 to listOf(element = key)))
                }
            }
            lists.clearWithValue(v = 7)
            listener.join()
        }
        assertEquals(
            expected = mapOf(pair = 100 to keys),
            actual = source.getAll(),
        )
    }
}
