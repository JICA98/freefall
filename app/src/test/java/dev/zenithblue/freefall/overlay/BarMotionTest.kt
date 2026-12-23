package dev.zenithblue.freefall.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The numbers behind the bar's movements: its boxes, its places, the pill's width. */
class BarMotionTest {
    private val pill = Box(400, 100, 280, 96)
    private val panel = Box(43, 100, 994, 420)

    @Test
    fun theWindowOfAMovementHoldsBothShapes() {
        val u = pill.union(panel)
        assertEquals(Box(43, 100, 994, 420), u)
        // Two boxes apart from each other: everything between them is inside too.
        assertEquals(Box(0, 0, 300, 250), Box(0, 0, 100, 50).union(Box(200, 200, 100, 50)))
        assertEquals(u, panel.union(pill))
    }

    @Test
    fun aMovementStartsAtOneBoxAndEndsAtTheOther() {
        assertEquals(pill, pill.lerp(panel, 0f))
        assertEquals(panel, pill.lerp(panel, 1f))
        val half = pill.lerp(panel, 0.5f)
        assertTrue(half.width in 281..993)
        assertTrue(half.left in 44..399)
        assertEquals(100, half.top)
        // Every box on the way lies inside the window of the movement.
        val u = pill.union(panel)
        for (i in 0..20) {
            val b = pill.lerp(panel, i / 20f)
            assertTrue(b.left >= u.left && b.right <= u.right && b.top >= u.top && b.bottom <= u.bottom)
        }
    }

    @Test
    fun aDropMaySwingPastItsPlaceButNeverLosesItsSize() {
        val above = pill.copy(top = -150)
        val past = above.lerp(pill, 1.08f)
        assertTrue(past.top > pill.top)
        assertEquals(pill.width, past.width)
        assertEquals(pill.height, past.height)
        // A shape that shrinks keeps at least one pixel, whatever the swing.
        assertEquals(1, Box(0, 0, 10, 10).lerp(Box(0, 0, 1, 1), 3f).width)
    }

    @Test
    fun thePlacesOnTheScreen() {
        assertEquals(400, BarMotion.left("top_center", 1080, 280, 21, 42))
        assertEquals(400, BarMotion.left("bottom", 1080, 280, 21, 42))
        assertEquals(21, BarMotion.left("top_left", 1080, 280, 21, 42))
        assertEquals(1080 - 280 - 21, BarMotion.left("top_right", 1080, 280, 21, 42))
        // A panel almost as wide as the screen is centred, whatever corner it was put in.
        assertEquals(10, BarMotion.left("top_left", 1080, 1060, 21, 42))
        assertEquals(10, BarMotion.left("top_right", 1080, 1060, 21, 42))
    }

    @Test
    fun thePillIsAsWideAsItsWordsWithinLimits() {
        assertEquals(300, BarMotion.pillWidth(natural = 300, min = 250, max = 990, floor = 0))
        assertEquals(250, BarMotion.pillWidth(natural = 180, min = 250, max = 990, floor = 0))
        assertEquals(990, BarMotion.pillWidth(natural = 1400, min = 250, max = 990, floor = 0))
    }

    @Test
    fun whileTheAgentWorksThePillOnlyGrows() {
        var floor = 0
        val seen = ArrayList<Int>()
        for (natural in listOf(300, 420, 280, 510, 330)) {
            floor = BarMotion.pillWidth(natural, 250, 990, floor)
            seen.add(floor)
        }
        assertEquals(listOf(300, 420, 420, 510, 510), seen)
        // The work is over: the floor is gone and the pill fits its words again.
        assertEquals(280, BarMotion.pillWidth(280, 250, 990, 0))
        // The floor never beats the widest the bar may be.
        assertEquals(600, BarMotion.pillWidth(300, 250, 600, 900))
    }

    @Test
    fun aLongWayTakesLongerButNoMovementIsSlow() {
        val small = BarMotion.durationMs(pill, pill.copy(width = 300), 2.625f)
        val large = BarMotion.durationMs(pill, panel, 2.625f)
        assertTrue(small in 160..200)
        assertTrue(large > small)
        assertTrue(large <= 320)
        assertEquals(160, BarMotion.durationMs(pill, pill, 2.625f))
    }
}
