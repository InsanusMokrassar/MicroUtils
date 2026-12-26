import dev.inmo.micro_utils.coroutines.lockerStripe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Checks that all signed hash codes map into the configured number of lock stripes. */
class LockerStripeTests {
    /** The default covers exactly 256 stripes and wraps negative hashes into the same range. */
    @Test
    fun defaultStripes() {
        assertEquals(
            expected = (0..255).toSet(),
            actual = (-255..255).map {
                it.lockerStripe()
            }.toSet()
        )
        assertEquals(
            expected = 255,
            actual = (-1).lockerStripe()
        )
        assertEquals(
            expected = 0,
            actual = null.lockerStripe()
        )
    }

    /** A custom bound can be one or a non-power of two, even for the smallest signed integer. */
    @Test
    fun customStripes() {
        assertEquals(
            expected = 0,
            actual = Int.MAX_VALUE.lockerStripe(maxExcluding = 1)
        )
        assertEquals(
            expected = 5,
            actual = Int.MIN_VALUE.lockerStripe(maxExcluding = 7)
        )
        assertEquals(
            expected = 1,
            actual = 8.lockerStripe(maxExcluding = 7)
        )
    }

    /** An empty or negative range cannot select a stripe. */
    @Test
    fun rejectsNonPositiveBounds() {
        assertFailsWith<IllegalArgumentException> {
            1.lockerStripe(maxExcluding = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            1.lockerStripe(maxExcluding = -1)
        }
    }
}
