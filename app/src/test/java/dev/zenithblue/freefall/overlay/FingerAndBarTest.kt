package dev.zenithblue.freefall.overlay

import android.view.accessibility.AccessibilityWindowInfo
import dev.zenithblue.freefall.a11y.NodeWalker
import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.Dir
import dev.zenithblue.freefall.act.KeyName
import dev.zenithblue.freefall.act.Target
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.state.RawNode
import dev.zenithblue.freefall.state.RawWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerAndBarTest {
    private val button = RawNode(left = 100, top = 200, right = 300, bottom = 300, clickable = true)

    @Test
    fun onlyDeliberateMakesTheDispatcherWait() {
        assertEquals(0L, Speed.FAST.moveMs)
        assertEquals(0L, Speed.FAST.waitMs)
        assertEquals(120L, Speed.BALANCED.moveMs)
        assertEquals(0L, Speed.BALANCED.waitMs)
        assertEquals(350L, Speed.DELIBERATE.moveMs)
        assertEquals(350L, Speed.DELIBERATE.waitMs)
        assertEquals(Speed.BALANCED, Speed.of(null))
        assertEquals(Speed.BALANCED, Speed.of("warp"))
        assertEquals(Speed.FAST, Speed.of("fast"))
    }

    @Test
    fun everyActionThatTouchesTheScreenHasAnEffect() {
        fun effect(a: Action, target: RawNode? = button) = FingerPlan.effect(a, target, 1080, 2400)
        assertEquals(FingerEffect.Tap(200f, 250f), effect(Action.Tap(Target.Id("e5"))))
        assertEquals(FingerEffect.Tap(540f, 1200f), effect(Action.Tap(Target.Point(500, 500)), null))
        assertEquals(FingerEffect.LongPress(200f, 250f, FingerPlan.LONG_PRESS_MS), effect(Action.LongPress(Target.Id("e5"))))
        assertEquals(FingerEffect.Swipe(540f, 1920f, 540f, 480f, 250), effect(Action.Swipe(500, 800, 500, 200, 250), null))
        // Scrolling down drags the content upwards, across the middle of the list.
        val list = RawNode(left = 0, top = 400, right = 1080, bottom = 2400, scrollable = true)
        val down = effect(Action.Scroll("e2", Dir.DOWN), list) as FingerEffect.Swipe
        assertEquals(540f, down.x1, 0.01f)
        assertTrue(down.y1 > down.y2)
        val left = effect(Action.Scroll(null, Dir.LEFT), null) as FingerEffect.Swipe
        assertTrue(left.x2 > left.x1)
        assertEquals(FingerEffect.Type(100f, 200f, 300f, 300f, false), effect(Action.Type("e5", "hello", false)))
        assertEquals(FingerEffect.Key(KeyName.BACK), effect(Action.Key(KeyName.BACK)))
        assertEquals(FingerEffect.Key(KeyName.HOME), effect(Action.Key(KeyName.HOME)))
        assertEquals(FingerEffect.OpenApp("com.android.settings", "Settings"), effect(Action.OpenApp("com.android.settings", "Settings")))
        assertEquals(FingerEffect.OpenApp("com.android.settings", "settings"), effect(Action.OpenApp("com.android.settings")))
    }

    @Test
    fun actionsWithoutAPlaceShowNothing() {
        fun effect(a: Action, target: RawNode? = null) = FingerPlan.effect(a, target, 1080, 2400)
        assertEquals(FingerEffect.None, effect(Action.WaitMs(100)))
        assertEquals(FingerEffect.None, effect(Action.WaitStable))
        assertEquals(FingerEffect.None, effect(Action.Done("ok")))
        assertEquals(FingerEffect.None, effect(Action.OpenUrl("https://example.com")))
        assertEquals(FingerEffect.None, effect(Action.Tap(Target.Id("e5")))) // the id was not resolved
        assertEquals(FingerEffect.None, effect(Action.Type(null, "x", false)))
    }

    @Test
    fun aPasswordFieldIsOutlinedButMarked() {
        val pw = RawNode(left = 0, top = 0, right = 500, bottom = 100, editable = true, password = true)
        val e = FingerPlan.effect(Action.Type("e1", "secret", false), pw, 1080, 2400) as FingerEffect.Type
        assertTrue(e.password)
        // What the bar says about typing never contains the text.
        assertEquals("Typing…", BarModel.describe(e))
    }

    @Test
    fun sayReplacesAndStreamAppends() {
        val m = BarModel()
        m.onSay("Opening Display…", stream = false)
        assertEquals("Opening Display…", m.reply)
        m.onSay("Looking for ", stream = false)
        assertEquals("Opening Display…", m.previousReply)
        m.onSay("dark ", stream = true)
        m.onSay("theme", stream = true)
        assertEquals("Looking for dark theme", m.reply)
        m.onUserText()
        assertEquals("", m.reply)
        assertEquals("", m.previousReply)
        // A reply cannot grow without limit.
        repeat(100) { m.onSay("0123456789", stream = true) }
        assertEquals(BarModel.MAX_REPLY, m.reply.length)
    }

    @Test
    fun theStatusLineSaysWhoIsInControlFirst() {
        val m = BarModel()
        assertEquals("Ready", m.statusLine(AgentState.RUNNING, working = false, listening = false))
        m.onSay("First line\nTurning off dark theme", stream = false)
        assertEquals("Turning off dark theme", m.statusLine(AgentState.RUNNING, false, false))
        m.doing = "Tapping…"
        assertEquals("Tapping…", m.statusLine(AgentState.RUNNING, working = true, listening = false))
        m.onStatus("Step 2 of 4 · Display settings")
        assertEquals("Step 2 of 4 · Display settings", m.statusLine(AgentState.RUNNING, true, false))
        assertEquals("Listening…", m.statusLine(AgentState.RUNNING, true, listening = true))
        assertEquals("Paused – you're in control", m.statusLine(AgentState.PAUSED_BY_USER, true, true))
        assertEquals("Resuming in 2… touch to stay in control", m.statusLine(AgentState.PAUSED_BY_USER, false, false, countdown = 2))
        assertEquals("Stopped", m.statusLine(AgentState.STOPPED, true, true))
        assertEquals("Opening Settings…", BarModel.describe(FingerEffect.OpenApp("com.android.settings", "Settings")))
        assertEquals("Going back…", BarModel.describe(FingerEffect.Key(KeyName.BACK)))
        assertEquals("", BarModel.describe(FingerEffect.None))
        assertTrue(BarModel.clip("x".repeat(200), 80).length == 80)
    }

    /** docs/08 §9: what Freefall draws must never be in the tree it sends to the model. */
    @Test
    fun ourOwnOverlayWindowsAreNeverRead() {
        assertEquals(-1, NodeWalker.mapWindowType(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY))
        assertEquals(-1, NodeWalker.mapWindowType(AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER))
        assertEquals(RawWindow.TYPE_APPLICATION, NodeWalker.mapWindowType(AccessibilityWindowInfo.TYPE_APPLICATION))
        assertEquals(RawWindow.TYPE_INPUT_METHOD, NodeWalker.mapWindowType(AccessibilityWindowInfo.TYPE_INPUT_METHOD))
        assertEquals(RawWindow.TYPE_SYSTEM, NodeWalker.mapWindowType(AccessibilityWindowInfo.TYPE_SYSTEM))
        assertFalse(NodeWalker.mapWindowType(4) >= 0)
    }
}
