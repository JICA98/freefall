package dev.zenithblue.freefall.a11y

/**
 * When to look at the screen again although nothing reported a change.
 *
 * States are built when accessibility events arrive. That leaves a hole: a window can be in
 * the system's list before its content can be read (an app that starts cold; seen with
 * Settings search on the CI emulator, where the state held only the keyboard for 23 s). The
 * events for that window have then come and gone, the walk found nothing in it, and nothing
 * else happens on a screen that is in fact complete. So after a walk that found an application
 * window without content, the screen is walked again after [delaysMs], a few times, until a
 * walk finds content. A screen that really is empty costs those few walks and no more.
 *
 * Build thread only. Plain Kotlin, unit tested.
 */
class Relook(private val delaysMs: LongArray = DEFAULT_DELAYS_MS) {
    private var tries = 0

    /** How many looks in a row found the screen incomplete. For the log. */
    val attempt: Int get() = tries

    /**
     * To be called after every walk.
     *
     * @param incomplete the walk found an application window it could not read, or none with content
     * @return in how many ms to walk again, or null: the screen is complete, or it was tried often enough
     */
    fun after(incomplete: Boolean): Long? {
        if (!incomplete) {
            tries = 0
            return null
        }
        return if (tries < delaysMs.size) delaysMs[tries++] else null
    }

    companion object {
        /** About 8 s in all; a cold start on a slow emulator took a second or two. */
        val DEFAULT_DELAYS_MS = longArrayOf(250, 500, 1000, 2000, 4000)
    }
}
