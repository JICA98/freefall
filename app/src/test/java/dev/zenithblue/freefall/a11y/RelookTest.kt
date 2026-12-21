package dev.zenithblue.freefall.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelookTest {
    @Test
    fun aCompleteScreenIsNotLookedAtAgain() {
        val r = Relook()
        assertNull(r.after(incomplete = false))
        assertNull(r.after(incomplete = false))
        assertEquals(0, r.attempt)
    }

    @Test
    fun anIncompleteScreenIsLookedAtAgainWithLongerPauses() {
        val r = Relook()
        val got = (1..5).map { r.after(incomplete = true) }
        assertEquals(listOf(250L, 500L, 1000L, 2000L, 4000L), got)
        assertEquals(5, r.attempt)
    }

    @Test
    fun itGivesUpOnAScreenThatStaysEmpty() {
        val r = Relook(longArrayOf(10, 20))
        assertEquals(10L, r.after(true))
        assertEquals(20L, r.after(true))
        assertNull(r.after(true))
        assertNull(r.after(true))
    }

    @Test
    fun aCompleteWalkStartsTheCountAgain() {
        val r = Relook(longArrayOf(10, 20))
        assertEquals(10L, r.after(true))
        assertEquals(20L, r.after(true))
        assertNull(r.after(false))
        assertEquals(0, r.attempt)
        // The next app that comes up slowly gets its looks too.
        assertEquals(10L, r.after(true))
    }

    @Test
    fun afterGivingUpAnEventDrivenCompleteWalkAlsoResets() {
        val r = Relook(longArrayOf(10))
        assertEquals(10L, r.after(true))
        assertNull(r.after(true))
        assertNull(r.after(false))
        assertEquals(10L, r.after(true))
    }
}
