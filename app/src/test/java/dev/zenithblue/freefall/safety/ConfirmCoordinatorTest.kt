package dev.zenithblue.freefall.safety

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConfirmCoordinatorTest {
    private class FakeUi : ConfirmCoordinator.Ui {
        var shown = 0
        var hidden = 0
        override fun show(reason: String, text: String, countdownMs: Long) { shown++ }
        override fun hide() { hidden++ }
    }

    @Test
    fun countdownWithoutAnyApprovalCancels() = runTest {
        val ui = FakeUi()
        val c = ConfirmCoordinator(ui)
        val r = async { c.request("a1", 0, "send", "Send") }
        runCurrent()
        assertTrue(c.active)
        advanceTimeBy(2999)
        assertFalse(r.isCompleted)
        advanceTimeBy(2)
        assertEquals(ConfirmCoordinator.Outcome.TIMEOUT, r.await())
        assertEquals(1, ui.shown)
        assertEquals(1, ui.hidden)
        assertFalse(c.active)
    }

    @Test
    fun controllerApprovalProceedsWhenTheCountdownEnds() = runTest {
        val c = ConfirmCoordinator(FakeUi())
        val r = async { c.request("a1", 0, "send", "Send") }
        runCurrent()
        assertTrue(c.onController("a1", 0, true))
        advanceTimeBy(1000)
        assertFalse("the user keeps the rest of the countdown to cancel", r.isCompleted)
        advanceTimeBy(2100)
        assertEquals(ConfirmCoordinator.Outcome.PROCEED, r.await())
    }

    @Test
    fun userCancelWinsEvenAfterControllerApproval() = runTest {
        val c = ConfirmCoordinator(FakeUi())
        val r = async { c.request("a1", 0, "send", "Send") }
        runCurrent()
        c.onController("a1", 0, true)
        c.onUser(false)
        assertEquals(ConfirmCoordinator.Outcome.CANCELLED_BY_USER, r.await())
    }

    @Test
    fun userAllowProceedsAtOnce() = runTest {
        val c = ConfirmCoordinator(FakeUi())
        val r = async { c.request("a1", 0, "send", "Send") }
        runCurrent()
        c.onUser(true)
        assertEquals(ConfirmCoordinator.Outcome.PROCEED, r.await())
    }

    @Test
    fun controllerDenyCancelsAndOtherIdsAreIgnored() = runTest {
        val c = ConfirmCoordinator(FakeUi())
        val r = async { c.request("a1", 2, "pay", "Pay now") }
        runCurrent()
        assertFalse(c.onController("a9", 2, true))
        assertFalse(c.onController("a1", 0, true))
        assertTrue(c.onController("a1", 2, false))
        assertEquals(ConfirmCoordinator.Outcome.DENIED_BY_CONTROLLER, r.await())
        assertFalse(c.onController("a1", 2, true)) // nothing pending any more
    }
}
