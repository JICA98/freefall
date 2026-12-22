package dev.zenithblue.freefall.safety

/**
 * Which of the two sheets is on screen, and who gets its Allow or Cancel.
 *
 * The review sheet of an action ([ConfirmCoordinator]) and a planner's question
 * ([AskCoordinator]) share one place on the screen, so only one can be up. A tap must go to the
 * one the user is looking at and to no other: an Allow on "Press Delete?" is never an answer to
 * a question that the sheet no longer shows.
 *
 * - A review takes the place of a question. The question is answered at once, as "busy" (a no),
 *   so the planner does not wait for an answer nobody can give.
 * - A question is not shown while a review is up, and is answered the same way.
 * - Each sheet's buttons answer only as long as that sheet is the one showing.
 *
 * Plain logic, no Android; the overlay calls it around every show, hide and tap.
 */
class SheetDesk(
    /** Answers an open question "busy". Does nothing when none is open. */
    private val supersedeQuestion: () -> Unit,
    private val answerQuestion: (Boolean) -> Unit,
    private val answerReview: (Boolean) -> Unit,
) {
    enum class Kind { REVIEW, QUESTION }

    private var up: Kind? = null

    val showing: Kind? get() = synchronized(this) { up }

    /** A sheet is about to go up. False: it must not, and nothing changes on the screen. */
    fun shows(kind: Kind): Boolean {
        val review = synchronized(this) {
            when {
                kind == Kind.REVIEW -> {
                    up = kind
                    true
                }
                up == Kind.REVIEW -> false   // a question while a review is up: not shown
                else -> {
                    up = kind
                    return true
                }
            }
        }
        // A review replaces the question, or keeps its place: either way nobody can answer it.
        supersedeQuestion()
        return review
    }

    /** That sheet's time is over. True when it is the one on screen and has to be taken down. */
    fun hides(kind: Kind): Boolean = synchronized(this) {
        if (up != kind) return false
        up = null
        true
    }

    /** Every window is gone (the session closed). */
    fun clear() = synchronized(this) { up = null }

    /** Allow or Cancel on the sheet of that kind. Taken only while that sheet is the one showing. */
    fun answer(kind: Kind, allow: Boolean): Boolean {
        synchronized(this) { if (up != kind) return false }
        if (kind == Kind.QUESTION) answerQuestion(allow) else answerReview(allow)
        return true
    }
}
