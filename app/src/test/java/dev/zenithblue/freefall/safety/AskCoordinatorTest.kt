package dev.zenithblue.freefall.safety

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AskCoordinatorTest {
    private class FakeUi : AskCoordinator.Ui {
        val shown = CountDownLatch(1)
        val log = mutableListOf<String>()

        @Synchronized
        override fun showQuestion(text: String, countdownMs: Long) {
            log.add("show:$text:$countdownMs")
            shown.countDown()
        }

        @Synchronized
        override fun hideQuestion() {
            log.add("hide")
        }
    }

    /** Asks on another thread, lets [answer] run once the sheet is up, returns the outcome. */
    private fun ask(ui: FakeUi, c: AskCoordinator, ms: Long = 5000, answer: () -> Unit = {}): AskCoordinator.Outcome {
        var outcome: AskCoordinator.Outcome? = null
        val t = thread { outcome = c.ask("Send it?", ms) }
        assertTrue(ui.shown.await(2, TimeUnit.SECONDS))
        answer()
        t.join(10_000)
        return outcome!!
    }

    @Test
    fun allowIsAYesByTheUser() {
        val ui = FakeUi()
        val c = AskCoordinator(ui)
        val o = ask(ui, c) { assertTrue(c.onUser(true)) }
        assertEquals(AskCoordinator.Outcome.YES, o)
        assertTrue(o.ok)
        assertEquals("user", o.by)
        assertEquals(listOf("show:Send it?:5000", "hide"), ui.log)
        assertFalse(c.active)
    }

    @Test
    fun cancelIsANoByTheUser() {
        val ui = FakeUi()
        val c = AskCoordinator(ui)
        val o = ask(ui, c) { c.onUser(false) }
        assertEquals(AskCoordinator.Outcome.NO, o)
        assertFalse(o.ok)
        assertEquals("user", o.by)
    }

    @Test
    fun noAnswerInTimeIsANo() {
        val ui = FakeUi()
        val c = AskCoordinator(ui)
        val o = ask(ui, c, ms = 60)
        assertEquals(AskCoordinator.Outcome.TIMEOUT, o)
        assertFalse(o.ok)
        assertEquals("timeout", o.by)
        assertEquals("hide", ui.log.last())
    }

    @Test
    fun aSecondQuestionIsTurnedAwayAndTheFirstStaysUp() {
        val ui = FakeUi()
        val c = AskCoordinator(ui)
        val o = ask(ui, c) {
            assertTrue(c.active)
            assertEquals(AskCoordinator.Outcome.BUSY, c.ask("Another?", 5000))
            assertEquals(1, ui.log.size) // nothing shown, nothing hidden for the second
            c.onUser(true)
        }
        assertEquals(AskCoordinator.Outcome.YES, o)
    }

    @Test
    fun whileTheReviewSheetIsUpNothingIsShown() {
        val ui = FakeUi()
        val c = AskCoordinator(ui)
        val o = c.ask("Send it?", 5000, busy = true)
        assertEquals(AskCoordinator.Outcome.BUSY, o)
        assertFalse(o.ok)
        assertEquals("busy", o.by)
        assertTrue(ui.log.isEmpty())
    }

    @Test
    fun aPressWithNoQuestionUpIsNotTaken() {
        val c = AskCoordinator(FakeUi())
        assertFalse(c.onUser(true))
        c.cancel() // nothing to cancel: no error
    }

    @Test
    fun stoppingTheAgentAnswersNo() {
        val ui = FakeUi()
        val c = AskCoordinator(ui)
        val o = ask(ui, c) { c.cancel() }
        assertEquals(AskCoordinator.Outcome.NO, o)
    }

    @Test
    fun aQuestionWhoseSheetIsReplacedIsAnsweredBusyAndALaterAllowChangesNothing() {
        val ui = FakeUi()
        val c = AskCoordinator(ui)
        val o = ask(ui, c) {
            c.supersede()
            c.onUser(true) // too late: the answer is given
        }
        assertEquals(AskCoordinator.Outcome.BUSY, o)
        assertFalse(o.ok)
        c.supersede() // nothing open: no error
    }

    @Test
    fun onlyAnAllowIsAYes() {
        assertEquals(listOf(AskCoordinator.Outcome.YES), AskCoordinator.Outcome.values().filter { it.ok })
    }
}
