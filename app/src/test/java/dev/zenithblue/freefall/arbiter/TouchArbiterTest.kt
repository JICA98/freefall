package dev.zenithblue.freefall.arbiter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchArbiterTest {
    private var now = 10_000_000_000L
    private fun ms(v: Long) = v * 1_000_000L
    private val events = ArrayList<String>()

    /** [eventPause] = the switch that also takes clicks and scrolls reported by apps for the user. */
    private fun arbiter(eventPause: Boolean = false) = TouchArbiter({ now }).also {
        it.eventPauseEnabled = eventPause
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
        val a = arbiter(eventPause = true)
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
        val a = arbiter(eventPause = true)
        a.actionStarted(now, gesture = true)
        a.onUserTouch(now + ms(10)) // the injected gesture itself
        a.onUiEvent(UiEvent.CLICKED, now + ms(20))
        now += ms(50)
        a.actionEnded(now, gesture = true)
        a.onUserTouch(now + ms(200)) // inside the 300 ms touch grace
        a.onUiEvent(UiEvent.SCROLLED, now + ms(900)) // the screen is still settling
        assertEquals(AgentState.RUNNING, a.state)

        a.actionSettled(now + ms(1000))
        a.onUiEvent(UiEvent.SCROLLED, now + ms(1200)) // within 300 ms of settling
        assertEquals(AgentState.RUNNING, a.state)
        a.onUiEvent(UiEvent.SCROLLED, now + ms(1400)) // after it: the user
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun anEarlySettleDoesNotEndTheMaskBeforeTheHoldTime() {
        val a = arbiter(eventPause = true)
        a.actionStarted(now, gesture = false)
        a.actionEnded(now, gesture = false) // default hold: 1 s
        a.actionSettled(now + ms(150)) // a quiet gap, the screen is not really done
        a.onUiEvent(UiEvent.SCROLLED, now + ms(900))
        assertEquals(AgentState.RUNNING, a.state)
        a.onUiEvent(UiEvent.SCROLLED, now + ms(1100))
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun openingAnAppHidesItsEventsForThreeSeconds() {
        val a = arbiter(eventPause = true)
        a.actionStarted(now, gesture = false)
        a.actionEnded(now, gesture = false, holdMs = TouchArbiter.LAUNCH_HOLD_MS)
        a.actionSettled(now + ms(200))
        a.onUiEvent(UiEvent.SCROLLED, now + ms(2500)) // the app's first screen scrolls into place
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
        val a = arbiter(eventPause = true)
        a.actionStarted(now, gesture = false)
        a.actionEnded(now, gesture = false)
        a.onUiEvent(UiEvent.CLICKED, now + ms(2900))
        assertEquals(AgentState.RUNNING, a.state)
        a.onUiEvent(UiEvent.CLICKED, now + ms(3100))
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun otherEventsAndDisabledEventPauseAreIgnored() {
        val a = arbiter(eventPause = true)
        a.onUiEvent(UiEvent.OTHER, now)
        assertEquals(AgentState.RUNNING, a.state)
        a.eventPauseEnabled = false
        a.onUiEvent(UiEvent.CLICKED, now)
        assertEquals(AgentState.RUNNING, a.state)
        a.onUserTouch(now) // real touches always count
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun byDefaultOnlyRealTouchesAndKeysPause() {
        val a = arbiter()
        assertFalse("the switch is off unless the user turns it on", TouchArbiter({ now }).eventPauseEnabled)
        for (kind in UiEvent.values()) a.onUiEvent(kind, now)
        assertEquals(AgentState.RUNNING, a.state)
        a.onUserTouch(now + ms(1), "key")
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
        a.resumeByUser()
        now += ms(1000)
        a.onUserTouch(now)
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun aPageThatChangesByItselfNeverPausesEvenWithTheSwitchOn() {
        val a = arbiter(eventPause = true)
        // A live web page or a carousel, long after the agent's last action.
        for (i in 0 until 200) {
            a.onUiEvent(UiEvent.WINDOW_STATE, now + ms(10_000L + i * 50))
            a.onUiEvent(UiEvent.TEXT_CHANGED, now + ms(10_000L + i * 50 + 10))
            a.onUiEvent(UiEvent.OTHER, now + ms(10_000L + i * 50 + 20)) // WINDOW_CONTENT_CHANGED and the rest
        }
        assertEquals(AgentState.RUNNING, a.state)
        assertEquals(emptyList<String>(), events)
        a.onUserTouch(now + ms(30_000)) // a real touch on that page still pauses at once
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
        assertEquals("touch", a.lastPauseCause)
    }

    @Test
    fun withTheSwitchOnClicksLongClicksAndScrollsCountOutsideOwnActions() {
        for (kind in listOf(UiEvent.CLICKED, UiEvent.LONG_CLICKED, UiEvent.SCROLLED)) {
            val a = arbiter(eventPause = true)
            a.actionStarted(now, gesture = false)
            a.onUiEvent(kind, now + ms(20)) // our own action is in flight
            assertEquals(AgentState.RUNNING, a.state)
            a.actionEnded(now + ms(50), gesture = false, holdMs = 0)
            a.actionSettled(now + ms(100))
            a.onUiEvent(kind, now + ms(5000))
            assertEquals(kind.name, AgentState.PAUSED_BY_USER, a.state)
            assertEquals("event ${kind.name}", a.lastPauseCause)
        }
    }

    @Test
    fun markSelfHidesTheAppsOwnEvents() {
        val a = arbiter(eventPause = true)
        a.markSelf(1000)
        a.onUiEvent(UiEvent.CLICKED, now + ms(500))
        assertEquals(AgentState.RUNNING, a.state)
        a.onUiEvent(UiEvent.CLICKED, now + ms(1500))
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

    /**
     * Seen on the CI emulator: the main thread was busy for about 320 ms when the agent clicked,
     * so the click's own outside-touch event arrived after the 300 ms grace and paused the agent.
     */
    @Test
    fun anOwnClickHeardLateByABusyMainThreadIsStillTheAgents() {
        val a = arbiter()
        a.actionStarted(now, gesture = true)
        a.actionEnded(now + ms(5), gesture = true)
        val arrival = now + ms(325) // after the grace
        val uptimeNowMs = 90_000L
        val madeMs = uptimeNowMs - 322 // the event itself is from 3 ms into the action
        val t = TouchArbiter.touchTimeNs(arrival, uptimeNowMs, madeMs)
        assertEquals(now + ms(3), t)
        assertTrue(a.isOwnTouch(t))
        a.onUserTouch(t)
        assertEquals(AgentState.RUNNING, a.state)
        // By its arrival alone it would have been the user's.
        assertFalse(a.isOwnTouch(arrival))
    }

    @Test
    fun aRealTouchAfterTheGraceStillPausesHoweverLateItIsHeard() {
        val a = arbiter()
        a.actionStarted(now, gesture = true)
        a.actionEnded(now + ms(5), gesture = true)
        val arrival = now + ms(900)
        val t = TouchArbiter.touchTimeNs(arrival, 90_000L, 90_000L - 400) // made 500 ms after the action
        assertEquals(now + ms(500), t)
        a.onUserTouch(t)
        assertEquals(AgentState.PAUSED_BY_USER, a.state)
    }

    @Test
    fun anEventTimeThatCannotBeRightIsNotUsed() {
        val arrival = now
        assertEquals(arrival, TouchArbiter.touchTimeNs(arrival, 90_000L, 0L)) // no time on the event
        assertEquals(arrival, TouchArbiter.touchTimeNs(arrival, 90_000L, 90_050L)) // from the future
        assertEquals(arrival, TouchArbiter.touchTimeNs(arrival, 90_000L, 90_000L - TouchArbiter.MAX_EVENT_WAIT_MS - 1))
        assertEquals(arrival, TouchArbiter.touchTimeNs(arrival, 90_000L, 90_000L)) // no wait at all
        assertEquals(arrival - ms(TouchArbiter.MAX_EVENT_WAIT_MS), TouchArbiter.touchTimeNs(arrival, 90_000L, 90_000L - TouchArbiter.MAX_EVENT_WAIT_MS))
    }
}
