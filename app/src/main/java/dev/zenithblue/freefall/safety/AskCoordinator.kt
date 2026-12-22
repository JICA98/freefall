package dev.zenithblue.freefall.safety

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One question from the planner to the user (`ask`, docs/04): a sheet with the question, Allow
 * and Cancel, and a countdown. The answer is the user's or it is no: when the time runs out
 * nothing is allowed, while another question or the app's own review sheet is up a new one is
 * turned away at once, and a question whose sheet is replaced by a review sheet is answered
 * "busy" the moment that happens ([supersede], [SheetDesk]).
 *
 * This is not the safety gate. An action the planner then sends is still checked by
 * [SafetyGateT1] and may get its own review sheet ([ConfirmCoordinator]).
 *
 * Plain blocking logic, no Android; the sheet is behind [Ui]. [ask] is called off the main thread.
 */
class AskCoordinator(private val ui: Ui) {

    interface Ui {
        fun showQuestion(text: String, countdownMs: Long)
        fun hideQuestion()
    }

    enum class Outcome(val ok: Boolean, val by: String) {
        YES(true, "user"),
        NO(false, "user"),
        TIMEOUT(false, "timeout"),
        BUSY(false, "busy"),
    }

    private val lock = Any()
    private var pending: CompletableFuture<Outcome>? = null

    val active: Boolean get() = synchronized(lock) { pending != null }

    /**
     * Shows the question and waits for the user, at most [ms].
     *
     * @param busy something else is asking the user right now (the review sheet of an action)
     */
    fun ask(text: String, ms: Long, busy: Boolean = false): Outcome {
        val mine = CompletableFuture<Outcome>()
        synchronized(lock) {
            if (busy || pending != null) return Outcome.BUSY
            pending = mine
        }
        ui.showQuestion(text, ms)
        try {
            return try {
                mine.get(ms, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                Outcome.TIMEOUT
            }
        } finally {
            synchronized(lock) { pending = null }
            ui.hideQuestion()
        }
    }

    /** The user pressed Allow or Cancel. False when no question is up (the press was for another sheet). */
    fun onUser(allow: Boolean): Boolean {
        val p = synchronized(lock) { pending } ?: return false
        p.complete(if (allow) Outcome.YES else Outcome.NO)
        return true
    }

    /**
     * The review sheet of an action takes the question's place on the screen: the question is
     * answered "busy", a no. The user can no longer see it, so no tap may answer it.
     */
    fun supersede() {
        synchronized(lock) { pending }?.complete(Outcome.BUSY)
    }

    /** The agent was stopped: an open question is answered no. */
    fun cancel() {
        synchronized(lock) { pending }?.complete(Outcome.NO)
    }

    companion object {
        const val DEFAULT_MS = 30_000
        const val MIN_MS = 3_000
        const val MAX_MS = 120_000
        const val MAX_TEXT = 200
    }
}
