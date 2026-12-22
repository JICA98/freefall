package dev.zenithblue.freefall.safety

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The review sheet of an action and a planner's question share one place on the screen. These
 * tests drive [SheetDesk] with the real [AskCoordinator], the way the overlay does: a tap is
 * for the sheet the user sees, and for no other.
 */
class SheetDeskTest {
    /** The overlay's part, without windows: what is on screen, and the taps. */
    private inner class Screen : AskCoordinator.Ui {
        val ask = AskCoordinator(this)
        val reviewAnswers = mutableListOf<Boolean>()
        val desk = SheetDesk(
            supersedeQuestion = { ask.supersede() },
            answerQuestion = { ask.onUser(it) },
            answerReview = { synchronized(reviewAnswers) { reviewAnswers.add(it) } },
        )
        val questionUp = CountDownLatch(1)
        @Volatile var sheet: String? = null
        @Volatile var removed = 0

        override fun showQuestion(text: String, countdownMs: Long) {
            if (desk.shows(SheetDesk.Kind.QUESTION)) sheet = "question"
            questionUp.countDown()
        }

        override fun hideQuestion() {
            if (desk.hides(SheetDesk.Kind.QUESTION)) take()
        }

        /** ConfirmCoordinator.Ui.show, as the overlay does it. */
        fun showReview() {
            if (desk.shows(SheetDesk.Kind.REVIEW)) sheet = "review"
        }

        /** ConfirmCoordinator.Ui.hide. */
        fun hideReview() {
            if (desk.hides(SheetDesk.Kind.REVIEW)) take()
        }

        private fun take() {
            sheet = null
            removed++
        }

        /** The user taps a button of the sheet of that kind. */
        fun tap(kind: SheetDesk.Kind, allow: Boolean) = desk.answer(kind, allow)

        /** A question on its own thread; [during] runs once its sheet had its turn to come up. */
        fun question(ms: Long = 5000, during: () -> Unit): AskCoordinator.Outcome {
            var outcome: AskCoordinator.Outcome? = null
            val t = thread { outcome = ask.ask("Send it?", ms) }
            assertTrue(questionUp.await(2, TimeUnit.SECONDS))
            during()
            t.join(10_000)
            return outcome!!
        }
    }

    @Test
    fun allowOnAReviewThatReplacedAQuestionIsNotAYesToTheQuestion() {
        val s = Screen()
        val o = s.question {
            assertEquals("question", s.sheet)
            // An action hits the safety gate: its review sheet takes the question's place.
            s.showReview()
            assertEquals("review", s.sheet)
            // The user reads "Press Delete?" and taps Allow.
            assertTrue(s.tap(SheetDesk.Kind.REVIEW, true))
        }
        // The question was answered when it left the screen, and not with a yes.
        assertEquals(AskCoordinator.Outcome.BUSY, o)
        assertFalse(o.ok)
        assertEquals("busy", o.by)
        // The review got the Allow, once.
        assertEquals(listOf(true), s.reviewAnswers)
        // The question's own clean-up did not take the review sheet down.
        assertEquals("review", s.sheet)
        assertEquals(0, s.removed)
        s.hideReview()
        assertNull(s.sheet)
        assertEquals(1, s.removed)
    }

    @Test
    fun theQuestionIsAnsweredAtOnceAndNotWhenItsTimeRunsOut() {
        val s = Screen()
        val started = System.nanoTime()
        val o = s.question(ms = 60_000) { s.showReview() }
        assertEquals(AskCoordinator.Outcome.BUSY, o)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000)
    }

    @Test
    fun aTapMeantForTheQuestionSheetDoesNothingOnceTheReviewIsUp() {
        val s = Screen()
        val o = s.question {
            s.showReview()
            // The old sheet's button, pressed in the moment it was replaced.
            assertFalse(s.tap(SheetDesk.Kind.QUESTION, true))
        }
        assertEquals(AskCoordinator.Outcome.BUSY, o)
        assertTrue(s.reviewAnswers.isEmpty())
    }

    @Test
    fun aQuestionThatComesUpBehindAReviewIsNotShownAndIsANo() {
        val s = Screen()
        s.showReview()
        // The planner asked a moment before the review began, so `busy` was still false.
        val o = s.question { assertEquals("review", s.sheet) }
        assertEquals(AskCoordinator.Outcome.BUSY, o)
        assertEquals("review", s.sheet)
        assertEquals(0, s.removed)
        assertTrue(s.tap(SheetDesk.Kind.REVIEW, false))
        assertEquals(listOf(false), s.reviewAnswers)
    }

    @Test
    fun aQuestionAloneIsAnsweredByItsOwnSheet() {
        val s = Screen()
        val o = s.question {
            // A tap that claims to be the review's is not taken while the question is up.
            assertFalse(s.tap(SheetDesk.Kind.REVIEW, true))
            assertTrue(s.tap(SheetDesk.Kind.QUESTION, true))
        }
        assertEquals(AskCoordinator.Outcome.YES, o)
        assertTrue(s.reviewAnswers.isEmpty())
        assertNull(s.sheet)
        assertEquals(1, s.removed)
    }

    @Test
    fun aReviewAloneIsAnsweredByItsOwnSheet() {
        val s = Screen()
        s.showReview()
        assertFalse(s.tap(SheetDesk.Kind.QUESTION, true))
        assertTrue(s.tap(SheetDesk.Kind.REVIEW, true))
        assertEquals(listOf(true), s.reviewAnswers)
        s.hideReview()
        // Nothing is up: no tap is taken, and a late hide changes nothing.
        assertFalse(s.tap(SheetDesk.Kind.REVIEW, true))
        s.hideReview()
        assertEquals(1, s.removed)
        assertNull(s.desk.showing)
    }

    @Test
    fun closingTheSessionForgetsTheSheet() {
        val s = Screen()
        s.showReview()
        s.desk.clear()
        assertFalse(s.tap(SheetDesk.Kind.REVIEW, true))
        assertTrue(s.reviewAnswers.isEmpty())
    }
}
