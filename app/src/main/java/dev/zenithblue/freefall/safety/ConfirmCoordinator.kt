package dev.zenithblue.freefall.safety

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs one CONFIRM round (spec 03 §8): the sheet is shown for [countdownMs]; the user can
 * allow or cancel at once; the controller can approve or deny with `confirm{aid,i,ok}`.
 * When the countdown ends the action proceeds only if the controller already approved.
 * Pure coroutine logic; the sheet itself is behind [Ui].
 */
class ConfirmCoordinator(private val ui: Ui, private val countdownMs: Long = DEFAULT_COUNTDOWN_MS) {

    interface Ui {
        fun show(reason: String, text: String, countdownMs: Long)
        fun hide()
    }

    enum class Outcome { PROCEED, CANCELLED_BY_USER, DENIED_BY_CONTROLLER, TIMEOUT }

    private class Pending(val aid: String, val i: Int) {
        val early = CompletableDeferred<Outcome>()

        @Volatile
        var controllerApproved = false
    }

    @Volatile
    private var pending: Pending? = null

    val active: Boolean get() = pending != null

    suspend fun request(aid: String, i: Int, reason: String, text: String): Outcome {
        val p = Pending(aid, i)
        pending = p
        ui.show(reason, text, countdownMs)
        try {
            val early = withTimeoutOrNull(countdownMs) { p.early.await() }
            return early ?: if (p.controllerApproved) Outcome.PROCEED else Outcome.TIMEOUT
        } finally {
            pending = null
            ui.hide()
        }
    }

    /** `confirm{aid,i,ok}` from the controller. Returns false when nothing matching is pending. */
    fun onController(aid: String, i: Int, ok: Boolean): Boolean {
        val p = pending ?: return false
        if (p.aid != aid || p.i != i) return false
        if (ok) p.controllerApproved = true else p.early.complete(Outcome.DENIED_BY_CONTROLLER)
        return true
    }

    /** The user pressed Allow or Cancel on the sheet. */
    fun onUser(allow: Boolean) {
        pending?.early?.complete(if (allow) Outcome.PROCEED else Outcome.CANCELLED_BY_USER)
    }

    companion object {
        const val DEFAULT_COUNTDOWN_MS = 3000L
    }
}
