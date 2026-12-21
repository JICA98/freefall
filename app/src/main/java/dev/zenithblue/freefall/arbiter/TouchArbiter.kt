package dev.zenithblue.freefall.arbiter

enum class AgentState { RUNNING, PAUSED_BY_USER, STOPPED }

/** The accessibility event kinds the arbiter cares about. */
enum class UiEvent { CLICKED, LONG_CLICKED, SCROLLED, TEXT_CHANGED, WINDOW_STATE, OTHER }

/**
 * "The user always wins" (spec 03 §7). Decides whether something that happened on screen was
 * the user or the agent, and owns [AgentState]. Pure Kotlin with an injected clock.
 *
 * Two masks hide the agent's own work:
 *  - touches: while one of our gestures is in flight, plus [TOUCH_GRACE_MS] after it;
 *  - accessibility events: from the start of a device action until the screen has settled
 *    after it (plus [EVENT_GRACE_MS]), but at least the action's hold time (an app that was
 *    just opened keeps changing windows for a while) and at most [SETTLE_CAP_MS] after the
 *    action ended.
 *
 * What counts as the user (docs/09 §4): a real touch outside our own windows and a hardware
 * key, always. Accessibility events only when [eventPauseEnabled] is on, and then only a
 * click, a long click or a scroll outside the agent's own actions. A screen that changes by
 * itself (a live web page, a carousel) never counts.
 */
class TouchArbiter(
    private val nowNs: () -> Long,
    @Volatile var resumeIdleMs: Long = DEFAULT_RESUME_IDLE_MS,
) {
    interface Listener {
        fun onPaused(tNs: Long) {}
        fun onResumed(tNs: Long) {}
        fun onStopped(by: String) {}
    }

    @Volatile
    var state: AgentState = AgentState.RUNNING
        private set

    /**
     * Off by default: only real touches and keys pause the agent. On: a click, long click or
     * scroll reported by accessibility outside the agent's own actions pauses it too.
     */
    @Volatile
    var eventPauseEnabled: Boolean = false

    /** What caused the last pause: "touch", "key" or "event CLICKED" and the like. For the log. */
    @Volatile
    var lastPauseCause: String = ""
        private set

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Listener>()

    private var eventMaskFromNs = 0L
    private var eventMaskUntilNs = 0L
    private var eventMaskHoldNs = 0L
    private var touchMaskFromNs = 0L
    private var touchMaskUntilNs = 0L
    private var lastUserActivityNs = 0L
    private var lastVolumeDownNs = 0L

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    val lastUserActivity: Long
        @Synchronized get() = lastUserActivityNs

    // ---- the agent's own activity ------------------------------------------------------

    /** A device action starts now. [gesture] = it injects touches through dispatchGesture. */
    @Synchronized
    fun actionStarted(tNs: Long, gesture: Boolean) {
        eventMaskFromNs = tNs
        eventMaskUntilNs = Long.MAX_VALUE
        if (gesture) {
            touchMaskFromNs = tNs
            touchMaskUntilNs = Long.MAX_VALUE
        }
    }

    /**
     * @param holdMs keep hiding accessibility events for at least this long after the action,
     *   even when the screen looks settled sooner ([HOLD_MS], or [LAUNCH_HOLD_MS] for actions
     *   that open another app or screen).
     */
    @Synchronized
    fun actionEnded(tNs: Long, gesture: Boolean, holdMs: Long = HOLD_MS) {
        eventMaskUntilNs = tNs + SETTLE_CAP_MS * NS_PER_MS
        eventMaskHoldNs = tNs + holdMs.coerceIn(0L, SETTLE_CAP_MS) * NS_PER_MS
        if (gesture) touchMaskUntilNs = tNs + TOUCH_GRACE_MS * NS_PER_MS
    }

    /** The first stable state after the last action was built at [tNs]. */
    @Synchronized
    fun actionSettled(tNs: Long) {
        val until = maxOf(tNs + EVENT_GRACE_MS * NS_PER_MS, eventMaskHoldNs)
        if (until < eventMaskUntilNs) eventMaskUntilNs = until
    }

    /** Something the app itself does (opening the bench screen, a confirm sheet) for [ms]. */
    @Synchronized
    fun markSelf(ms: Long) {
        val now = nowNs()
        val until = now + ms * NS_PER_MS
        if (eventMaskUntilNs < now) eventMaskFromNs = now
        if (until > eventMaskUntilNs) eventMaskUntilNs = until
    }

    // ---- what the user does ------------------------------------------------------------

    fun onUiEvent(kind: UiEvent, tNs: Long) {
        if (!eventPauseEnabled) return
        // Window and content changes happen without anyone touching the phone, so they never count.
        if (kind != UiEvent.CLICKED && kind != UiEvent.LONG_CLICKED && kind != UiEvent.SCROLLED) return
        val masked = synchronized(this) { tNs in eventMaskFromNs..eventMaskUntilNs }
        if (!masked) userActivity(tNs, "event ${kind.name}")
    }

    /** A real touch outside our own windows, or ([cause] = "key") a hardware key. */
    /** True when a touch at [tNs] is one of the agent's own (a gesture or click in flight), not the user's. */
    fun isOwnTouch(tNs: Long): Boolean = synchronized(this) { tNs in touchMaskFromNs..touchMaskUntilNs }

    fun onUserTouch(tNs: Long, cause: String = "touch") {
        val masked = synchronized(this) { tNs in touchMaskFromNs..touchMaskUntilNs }
        if (!masked) userActivity(tNs, cause)
    }

    private fun userActivity(tNs: Long, cause: String) {
        val paused = synchronized(this) {
            lastUserActivityNs = tNs
            if (state == AgentState.RUNNING) {
                lastPauseCause = cause
                state = AgentState.PAUSED_BY_USER
                true
            } else {
                false
            }
        }
        if (paused) for (l in listeners) l.onPaused(tNs)
    }

    /** Volume-down twice within one second is the emergency stop. Returns true when it fired. */
    fun onVolumeDown(tNs: Long): Boolean {
        val fire = synchronized(this) {
            val hit = lastVolumeDownNs != 0L && tNs - lastVolumeDownNs <= DOUBLE_PRESS_MS * NS_PER_MS
            lastVolumeDownNs = if (hit) 0L else tNs
            hit
        }
        if (fire) stop("user")
        return fire
    }

    // ---- state changes -----------------------------------------------------------------

    /**
     * Controller asks to resume. Accepted only after [resumeIdleMs] without user activity,
     * and never from STOPPED. Returns true when the agent is RUNNING afterwards.
     */
    fun resumeByController(): Boolean {
        val now = nowNs()
        val resumed = synchronized(this) {
            when (state) {
                AgentState.RUNNING -> return true
                AgentState.STOPPED -> return false
                AgentState.PAUSED_BY_USER -> {
                    if (now - lastUserActivityNs < resumeIdleMs * NS_PER_MS) return false
                    state = AgentState.RUNNING
                    true
                }
            }
        }
        if (resumed) for (l in listeners) l.onResumed(now)
        return true
    }

    /** The user tapped the pill or pressed Start in the app: run again, also from STOPPED. */
    fun resumeByUser() {
        val now = nowNs()
        val resumed = synchronized(this) {
            if (state == AgentState.RUNNING) {
                false
            } else {
                state = AgentState.RUNNING
                // The tap that resumed us must not pause us again.
                touchMaskFromNs = now - TOUCH_GRACE_MS * NS_PER_MS
                touchMaskUntilNs = now + TOUCH_GRACE_MS * NS_PER_MS
                if (eventMaskUntilNs < now) eventMaskFromNs = now
                eventMaskUntilNs = maxOf(eventMaskUntilNs, now + TOUCH_GRACE_MS * NS_PER_MS)
                true
            }
        }
        if (resumed) for (l in listeners) l.onResumed(now)
    }

    fun stop(by: String) {
        val stopped = synchronized(this) {
            if (state == AgentState.STOPPED) {
                false
            } else {
                state = AgentState.STOPPED
                true
            }
        }
        if (stopped) for (l in listeners) l.onStopped(by)
    }

    companion object {
        const val DEFAULT_RESUME_IDLE_MS = 2000L
        const val TOUCH_GRACE_MS = 300L
        const val EVENT_GRACE_MS = 300L
        const val SETTLE_CAP_MS = 3000L
        const val HOLD_MS = 1000L
        const val LAUNCH_HOLD_MS = 3000L
        const val DOUBLE_PRESS_MS = 1000L
        const val NS_PER_MS = 1_000_000L

        /** An event that says it waited longer than this for the main thread is not believed. */
        const val MAX_EVENT_WAIT_MS = 5000L

        /**
         * When a touch happened, on the clock of the masks. A touch is heard about on the main
         * thread, and a busy main thread hears late: one of the agent's own clicks was heard
         * more than [TOUCH_GRACE_MS] after its action had ended and was taken for the user's
         * finger. The event carries the time it was made, so that time is used, not the time
         * it arrived.
         *
         * @param arrivalNs elapsedRealtimeNanos when the event reached the main thread
         * @param uptimeNowMs uptimeMillis at that same moment
         * @param eventTimeMs the event's own time (MotionEvent.getEventTime, uptimeMillis base)
         */
        fun touchTimeNs(arrivalNs: Long, uptimeNowMs: Long, eventTimeMs: Long): Long {
            val waitedMs = uptimeNowMs - eventTimeMs
            return if (eventTimeMs > 0L && waitedMs in 0L..MAX_EVENT_WAIT_MS) arrivalNs - waitedMs * NS_PER_MS else arrivalNs
        }
    }
}
