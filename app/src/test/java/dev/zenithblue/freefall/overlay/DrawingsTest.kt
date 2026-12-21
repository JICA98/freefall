package dev.zenithblue.freefall.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawingsTest {
    private val w = 1080
    private val h = 2400
    private val d = 3f

    /** e9 is a switch on the right; e2 is a row at the very top; e7 sits at the bottom edge. */
    private val nodes = mapOf(
        "e9" to intArrayOf(820, 700, 960, 740),
        "e2" to intArrayOf(0, 0, 1000, 40),
        "e7" to intArrayOf(100, 950, 900, 1000),
    )

    private fun place(item: DrawItem) = Drawings.place(item, { nodes[it] }, w, h, d)

    @Test
    fun circleAroundARowAsWideAsTheScreenStaysOnTheScreen() {
        val p = place(DrawItem("d1", DrawKind.CIRCLE, target = "e2"))!!
        val m = Drawings.EDGE_MARGIN * d
        assertEquals(m, p.left, 0.01f)
        assertEquals(m, p.top, 0.01f)
        assertEquals(w - m, p.right, 0.01f)
        assertEquals(40 * 2.4f + Drawings.CIRCLE_PAD * d, p.bottom, 0.01f)
    }

    @Test
    fun circleIsDrawnALittleLargerThanItsElement() {
        val p = place(DrawItem("d1", DrawKind.CIRCLE, target = "e9", text = "Tap here"))!!
        val pad = Drawings.CIRCLE_PAD * d
        assertEquals(820 * 1.08f - pad, p.left, 0.01f)
        assertEquals(700 * 2.4f - pad, p.top, 0.01f)
        assertEquals(960 * 1.08f + pad, p.right, 0.01f)
        assertEquals(740 * 2.4f + pad, p.bottom, 0.01f)
        // The close button is centred on the upper-left corner.
        assertEquals(p.left, p.closeX, 0.01f)
        assertEquals(p.top, p.closeY, 0.01f)
    }

    @Test
    fun aDrawingWhoseTargetIsNotOnScreenIsNotPlaced() {
        assertNull(place(DrawItem("d1", DrawKind.CIRCLE, target = "e404")))
        assertNull(place(DrawItem("d2", DrawKind.POINTER, target = "e404")))
        assertNull(place(DrawItem("d3", DrawKind.ARROW, target = "e404", from = Pt(500, 300))))
        assertNull(place(DrawItem("d4", DrawKind.NOTE, target = "e404", text = "x")))
        // Drawings at a fixed place need no element.
        assertNotNull(place(DrawItem("d5", DrawKind.NOTE, at = Pt(120, 700), text = "x")))
        assertNotNull(place(DrawItem("d6", DrawKind.POINTER, at = Pt(500, 500))))
    }

    @Test
    fun itFollowsItsElementWhenTheElementMoves() {
        val item = DrawItem("d1", DrawKind.CIRCLE, target = "e9")
        val before = place(item)!!
        val scrolled = mapOf("e9" to intArrayOf(820, 500, 960, 540))
        val after = Drawings.place(item, { scrolled[it] }, w, h, d)!!
        assertEquals(before.left, after.left, 0.01f)
        assertEquals(before.top - 200 * 2.4f, after.top, 0.01f)
        assertEquals(before.closeY - 200 * 2.4f, after.closeY, 0.01f)
    }

    @Test
    fun theCloseButtonStaysOnTheScreen() {
        val p = place(DrawItem("d1", DrawKind.CIRCLE, target = "e2"))!!
        val half = Drawings.CLOSE_SIZE * d / 2f
        assertTrue(p.left < half) // the circle's corner is nearer the edge than the button can go
        assertEquals(half, p.closeX, 0.01f)
        assertEquals(half, p.closeY, 0.01f)
    }

    @Test
    fun pointerSitsOnTheCentreOfItsElement() {
        val p = place(DrawItem("d4", DrawKind.POINTER, target = "e9"))!!
        assertEquals(890 * 1.08f, (p.left + p.right) / 2f, 0.01f)
        assertEquals(720 * 2.4f, (p.top + p.bottom) / 2f, 0.01f)
    }

    @Test
    fun noteGoesWhereItIsPutOrUnderItsElement() {
        val fixed = place(DrawItem("d3", DrawKind.NOTE, at = Pt(120, 700), text = "Dark theme lives under Display"))!!
        assertEquals(120 * 1.08f, fixed.left, 0.01f)
        assertEquals(700 * 2.4f, fixed.top, 0.01f)
        assertEquals(Drawings.NOTE_WIDTH * d, fixed.right - fixed.left, 0.01f)
        assertEquals(2, Drawings.noteLines("Dark theme lives under Display"))

        val under = place(DrawItem("d3", DrawKind.NOTE, target = "e9", text = "On"))!!
        assertTrue(under.top > 740 * 2.4f)
        // No room below an element at the bottom edge: the note goes above it.
        val above = place(DrawItem("d3", DrawKind.NOTE, target = "e7", text = "On"))!!
        assertTrue(above.bottom < 950 * 2.4f)
        // Never off the right edge.
        assertTrue(under.right <= w)
        assertEquals(1, Drawings.noteLines("On"))
        assertEquals(3, Drawings.noteLines("x".repeat(500)))
    }

    @Test
    fun arrowRunsFromItsStartToTheEdgeOfItsTarget() {
        val p = place(DrawItem("d2", DrawKind.ARROW, from = Pt(500, 300), target = "e9"))!!
        assertEquals(6, p.points.size)
        assertEquals(500 * 1.08f, p.points[0], 0.01f)
        assertEquals(300 * 2.4f, p.points[1], 0.01f)
        // It ends on the element's box, on the side that faces the start.
        assertEquals(820 * 1.08f, p.points[4], 0.01f)
        assertEquals(700 * 2.4f, p.points[5], 0.01f)
        // The close button is at the tail, so it never covers what the arrow points at.
        assertEquals(p.points[0], p.closeX, 0.01f)
        assertEquals(p.points[1], p.closeY, 0.01f)
        // Without a start the arrow still has a length.
        val auto = place(DrawItem("d2", DrawKind.ARROW, target = "e9"))!!
        assertTrue(kotlin.math.hypot(auto.points[4] - auto.points[0], auto.points[5] - auto.points[1]) > 100f)
    }

    @Test
    fun pathKeepsItsPointsAndItsBounds() {
        val p = place(DrawItem("d5", DrawKind.PATH, pts = listOf(Pt(100, 100), Pt(140, 120), Pt(180, 160))))!!
        assertEquals(6, p.points.size)
        assertEquals(100 * 1.08f, p.left, 0.01f)
        assertEquals(160 * 2.4f, p.bottom, 0.01f)
        assertNull(place(DrawItem("d5", DrawKind.PATH, pts = listOf(Pt(1, 1)))))
    }
}
