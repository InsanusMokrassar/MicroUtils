package full

import dev.inmo.micro_utils.repos.MapCRUDRepo
import dev.inmo.micro_utils.repos.MapKeyValueRepo
import dev.inmo.micro_utils.repos.MapKeyValuesRepo
import dev.inmo.micro_utils.repos.MapperRepo
import dev.inmo.micro_utils.repos.SimpleMapperRepo
import dev.inmo.micro_utils.repos.mappers.MapperCRUDRepo
import dev.inmo.micro_utils.repos.mappers.MapperKeyValueRepo
import dev.inmo.micro_utils.repos.mappers.MapperKeyValuesRepo
import dev.inmo.micro_utils.repos.mappers.MapperReadCRUDRepo
import dev.inmo.micro_utils.repos.mappers.MapperReadKeyValueRepo
import dev.inmo.micro_utils.repos.mappers.MapperReadKeyValuesRepo
import dev.inmo.micro_utils.repos.mappers.MapperWriteCRUDRepo
import dev.inmo.micro_utils.repos.mappers.MapperWriteKeyValueRepo
import dev.inmo.micro_utils.repos.mappers.MapperWriteKeyValuesRepo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** Exercise the mapper itself and each repository that implements its conversion API. */
class MapperRepoContractTests {
    /** Conversion errors should reach the caller without translation. */
    private val failure = IllegalArgumentException("Invalid representation")

    /** Use distinct key and value encodings so interchanged converters are detectable. */
    private val mapper = SimpleMapperRepo<String, String, String, String>(
        keyFromToTo = {
            if (isEmpty()) throw failure
            "key-$this"
        },
        keyToToFrom = {
            if (!startsWith(prefix = "key-")) throw failure
            removePrefix(prefix = "key-")
        },
        valueFromToTo = {
            if (isEmpty()) throw failure
            "value-$this"
        },
        valueToToFrom = {
            if (!startsWith(prefix = "value-")) throw failure
            removePrefix(prefix = "value-")
        }
    )

    /** Apply each check to the combined, read-only and write-only forms of each wrapper. */
    private suspend fun forEachMapper(check: suspend MapperRepo<String, String, String, String>.() -> Unit) {
        val crud = MapCRUDRepo<String, String, String>(
            updateCallback = { text, _, _ ->
                text
            }
        ) { text ->
            size.toString() to text
        }
        val kv = MapKeyValueRepo<String, String>()
        val kvs = MapKeyValuesRepo<String, String>()
        val implementations = listOf(
            mapper,
            MapperReadCRUDRepo(
                to = crud,
                mapper = mapper
            ),
            MapperWriteCRUDRepo(
                to = crud,
                mapper = mapper,
                inputMapper = mapper.valueMapper
            ),
            MapperCRUDRepo(
                to = crud,
                mapper = mapper,
                inputMapper = mapper.valueMapper
            ),
            MapperReadKeyValueRepo(
                to = kv,
                mapper = mapper
            ),
            MapperWriteKeyValueRepo(
                to = kv,
                mapper = mapper
            ),
            MapperKeyValueRepo(
                to = kv,
                mapper = mapper
            ),
            MapperReadKeyValuesRepo(
                to = kvs,
                mapper = mapper
            ),
            MapperWriteKeyValuesRepo(
                to = kvs,
                mapper = mapper
            ),
            MapperKeyValuesRepo(
                to = kvs,
                mapper = mapper
            )
        )
        for (implementation in implementations) {
            implementation.check()
        }
    }

    /** Compare the public conversion functions and the corresponding two-way mapper. */
    private suspend fun checkConversion(
        expected: String,
        convert: suspend (String) -> String,
        reverse: suspend (String) -> String
    ) {
        assertEquals(
            expected = expected,
            actual = convert("one")
        )
        assertEquals(
            expected = "one",
            actual = reverse(expected)
        )
        for (direction in listOf(
            convert,
            reverse
        )) {
            val thrown = assertFailsWith<IllegalArgumentException> {
                direction("")
            }
            assertSame(
                expected = failure,
                actual = thrown
            )
        }
    }

    /** Both entry points must use the key converters, including for invalid inputs. */
    @Test
    fun mapsKeysBothWays() = runTest {
        forEachMapper {
            checkConversion(
                expected = "key-one",
                convert = {
                    it.toOutKey()
                },
                reverse = {
                    it.toInnerKey()
                }
            )
            checkConversion(
                expected = "key-one",
                convert = keyMapper::convertToT2,
                reverse = keyMapper::convertToT1
            )
        }
    }

    /** Both entry points must use the value converters, including for invalid inputs. */
    @Test
    fun mapsValuesBothWays() = runTest {
        forEachMapper {
            checkConversion(
                expected = "value-one",
                convert = {
                    it.toOutValue()
                },
                reverse = {
                    it.toInnerValue()
                }
            )
            checkConversion(
                expected = "value-one",
                convert = valueMapper::convertToT2,
                reverse = valueMapper::convertToT1
            )
        }
    }
}
