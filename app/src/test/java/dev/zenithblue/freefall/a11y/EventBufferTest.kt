package dev.zenithblue.freefall.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventBufferTest {
    private fun ms(v: Long) = v * 1_000_000L

    @Test
    fun singleEventFiresAfterTheDebounceAndIsStable() {
        val b = EventBuffer(100, 400)
        assertTrue(b.idle)
        assertEquals(100L, b.onEvent(ms(1000)))
        assertFalse(b.idle)
        val d = b.onBuild(ms(1100))
        assertTrue(d.stable)
        assertEquals(ms(1000), d.tEventNs)
        assertNull(d.rearmMs)
        assertTrue(b.idle)
    }

    @Test
    fun eventsKeepPushingTheTimerUntilMaxWait() {
        val b = EventBuffer(100, 400)
        assertEquals(100L, b.onEvent(ms(1000)))
        assertEquals(100L, b.onEvent(ms(1080)))
        assertEquals(100L, b.onEvent(ms(1290)))
        // 1000 + 400 is the deadline: only 30 ms left at 1370.
        assertEquals(30L, b.onEvent(ms(1370)))
        val d = b.onBuild(ms(1400))
        assertFalse("forced by maxWait", d.stable)
        assertEquals(ms(1000), d.tEventNs)
        assertNotNull(d.rearmMs)
        assertTrue(d.rearmMs!! in 60L..80L)
        // No more events: the follow-up build is the stable one.
        val d2 = b.onBuild(ms(1471))
        assertTrue(d2.stable)
        assertEquals(ms(1370), d2.tEventNs)
        assertNull(d2.rearmMs)
    }

    @Test
    fun debounceIsClampedTo30To300() {
        val b = EventBuffer(5, 400)
        assertEquals(30L, b.debounceMs)
        b.debounceMs = 1000
        assertEquals(300L, b.debounceMs)
        b.debounceMs = 30
        assertEquals(30L, b.onEvent(ms(50)))
    }

    @Test
    fun tracksContentChangesAndCounts() {
        val b = EventBuffer()
        b.onEvent(ms(10))
        b.onEvent(ms(20), contentChange = true)
        b.onEvent(ms(30))
        assertEquals(ms(20), b.lastContentChangeNs)
        assertEquals(ms(30), b.lastEventNs)
        assertEquals(3L, b.eventCount)
    }
}
