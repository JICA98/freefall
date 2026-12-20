package dev.zenithblue.freefall.arbiter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchArbiterTest {
    private var now = 10_000_000_000L
    private fun ms(v: Long) = v * 1_000_000L
    private val events = ArrayList<String>()

    private fun arbiter() = TouchArbiter({ now }).also {
        it.addListener(object : TouchArbiter.Listener {
            override fun onPaused(tNs: Long) { events.add("paused") }
            override fun onResumed(tNs: Long) { events.add("resumed") }
            override fun onStopped(by: String) { events.add("stopped:$by") }
        })
    }

    @Test
    fun userTouchPausesAndResumeNeedsTwoQuietSeconds() {
        val a = arbiter()
        a.onUserTouch(now)
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
        now += ms(1500)
        assertFalse("resume within 2 s of the touch is refused", a.resumeByController())
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
        now += ms(600)
        assertTrue(a.resumeByController())
        assertEquals(AgentState.RUNNING, a.state)
        assertEquals(listOf("paused", "resumed"), events)
    }

    @Test
    fun theCauseOfAPauseIsRemembered() {
        val a = arbiter()
        a.onUiEvent(UiEvent.CLICKED, now)
        assertEquals("event CLICKED", a.lastPauseCause)
        a.resumeByUser()
        now += ms(1000)
        a.onUserTouch(now)
        assertEquals("touch", a.lastPauseCause)
        a.resumeByUser()
        now += ms(1000)
        a.onUserTouch(now, "key")
        assertEquals("key", a.lastPauseCause)
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun moreUserActivityWhilePausedRestartsTheIdleClock() {
        val a = arbiter()
        a.onUserTouch(now)
        now += ms(1900)
        a.onUserTouch(now)
        now += ms(1900)
        assertFalse(a.resumeByController())
        now += ms(200)
        assertTrue(a.resumeByController())
        assertEquals(listOf("paused", "resumed"), events) // paused is reported once
    }

    @Test
    fun ourOwnActionDoesNotCountAsUserActivity() {
        val a = arbiter()
        a.actionStarted(now, gesture = true)
        a.onUserTouch(now + ms(10)) // the injected gesture itself
        a.onUiEvent(UiEvent.CLICKED, now + ms(20))
        now += ms(50)
        a.actionEnded(now, gesture = true)
        a.onUserTouch(now + ms(200)) // inside the 300 ms touch grace
        a.onUiEvent(UiEvent.WINDOW_STATE, now + ms(900)) // the screen is still settling
        assertEquals(AgentState.RUNNING, a.state)

        a.actionSettled(now + ms(1000))
        a.onUiEvent(UiEvent.SCROLLED, now + ms(1200)) // within 300 ms of settling
        assertEquals(AgentState.RUNNING, a.state)
        a.onUiEvent(UiEvent.SCROLLED, now + ms(1400)) // after it: the user
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun anEarlySettleDoesNotEndTheMaskBeforeTheHoldTime() {
        val a = arbiter()
        a.actionStarted(now, gesture = false)
        a.actionEnded(now, gesture = false) // default hold: 1 s
        a.actionSettled(now + ms(150)) // a quiet gap, the screen is not really done
        a.onUiEvent(UiEvent.WINDOW_STATE, now + ms(900))
        assertEquals(AgentState.RUNNING, a.state)
        a.onUiEvent(UiEvent.WINDOW_STATE, now + ms(1100))
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun openingAnAppHidesWindowChangesForThreeSeconds() {
        val a = arbiter()
        a.actionStarted(now, gesture = false)
        a.actionEnded(now, gesture = false, holdMs = TouchArbiter.LAUNCH_HOLD_MS)
        a.actionSettled(now + ms(200))
        a.onUiEvent(UiEvent.WINDOW_STATE, now + ms(2500)) // the app finally shows its first screen
        assertEquals(AgentState.RUNNING, a.state)
        a.onUserTouch(now + ms(2600)) // a real touch still pauses at once
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun aTouchAfterTheGraceWindowPauses() {
        val a = arbiter()
        a.actionStarted(now, gesture = true)
        a.actionEnded(now + ms(50), gesture = true)
        a.onUserTouch(now + ms(400))
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun aRealTouchDuringANonGestureActionPauses() {
        val a = arbiter()
        a.actionStarted(now, gesture = false) // performAction click: no injected touch
        a.onUserTouch(now + ms(5))
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun settleMaskIsCappedAtThreeSeconds() {
        val a = arbiter()
        a.actionStarted(now, gesture = false)
        a.actionEnded(now, gesture = false)
        a.onUiEvent(UiEvent.WINDOW_STATE, now + ms(2900))
        assertEquals(AgentState.RUNNING, a.state)
        a.onUiEvent(UiEvent.WINDOW_STATE, now + ms(3100))
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun otherEventsAndDisabledEventPauseAreIgnored() {
        val a = arbiter()
        a.onUiEvent(UiEvent.OTHER, now)
        assertEquals(AgentState.RUNNING, a.state)
        a.eventPauseEnabled = false
        a.onUiEvent(UiEvent.CLICKED, now)
        assertEquals(AgentState.RUNNING, a.state)
        a.onUserTouch(now) // real touches always count
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun markSelfHidesTheAppsOwnWindowChanges() {
        val a = arbiter()
        a.markSelf(1000)
        a.onUiEvent(UiEvent.WINDOW_STATE, now + ms(500))
        assertEquals(AgentState.RUNNING, a.state)
        a.onUiEvent(UiEvent.WINDOW_STATE, now + ms(1500))
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun volumeDownTwiceWithinASecondStops() {
        val a = arbiter()
        assertFalse(a.onVolumeDown(now))
        assertFalse(a.onVolumeDown(now + ms(1500))) // too slow, counts as a new first press
        assertTrue(a.onVolumeDown(now + ms(2200)))
        assertEquals(AgentState.STOPPED, a.state)
        assertEquals(listOf("stopped:user"), events)
        now += ms(60_000)
        assertFalse("the controller cannot undo a stop", a.resumeByController())
        a.resumeByUser()
        assertEquals(AgentState.RUNNING, a.state)
    }

    @Test
    fun pillTapResumesAtOnceAndIsNotSeenAsANewTouch() {
        val a = arbiter()
        a.onUserTouch(now)
        now += ms(100)
        a.onUserTouch(now) // the finger going down on the pill
        a.resumeByUser()
        a.onUserTouch(now + ms(20)) // late delivery of the same tap
        assertEquals(AgentState.RUNNING, a.state)
        assertEquals(listOf("paused", "resumed"), events)
    }
}
