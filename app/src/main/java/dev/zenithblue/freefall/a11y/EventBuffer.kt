package dev.zenithblue.freefall.a11y

/**
 * Debounce bookkeeping (spec 03 §2), free of Android types so it can be unit tested.
 *
 * A build fires when no relevant event arrived for [debounceMs], or when [maxWaitMs] passed
 * since the first event that no build has covered yet, whichever comes first.
 */
class EventBuffer(
    debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
) {
    class Decision(
        /** True when the debounce fired, false when maxWait forced the build. */
        val stable: Boolean,
        /** Time of the first event this build covers, 0 when no event was pending. */
        val tEventNs: Long,
        /** When set, arm another build after this many ms to catch the screen settling. */
        val rearmMs: Long?,
    )

    @Volatile
    var debounceMs: Long = debounceMs.coerceIn(MIN_DEBOUNCE_MS, MAX_DEBOUNCE_MS)
        set(value) {
            field = value.coerceIn(MIN_DEBOUNCE_MS, MAX_DEBOUNCE_MS)
        }

    @Volatile
    var maxWaitMs: Long = maxWaitMs

    private var firstUnbuiltNs = 0L

    @get:Synchronized
    var lastEventNs = 0L
        private set

    @get:Synchronized
    var lastContentChangeNs = 0L
        private set

    @get:Synchronized
    var eventCount = 0L
        private set

    /** Records an event and returns how many ms from now the build should fire. */
    @Synchronized
    fun onEvent(nowNs: Long, contentChange: Boolean = false): Long {
        if (firstUnbuiltNs == 0L) firstUnbuiltNs = nowNs
        lastEventNs = nowNs
        if (contentChange) lastContentChangeNs = nowNs
        eventCount++
        val deadline = firstUnbuiltNs + maxWaitMs * NS_PER_MS
        val fireAt = minOf(nowNs + debounceMs * NS_PER_MS, deadline)
        return ((fireAt - nowNs).coerceAtLeast(0L) + NS_PER_MS - 1) / NS_PER_MS
    }

    /** Call when the build timer fires, right before walking the tree. */
    @Synchronized
    fun onBuild(nowNs: Long): Decision {
        val tEvent = firstUnbuiltNs
        val quietNs = nowNs - lastEventNs
        // Timers may fire a hair early; allow 2 ms.
        val stable = lastEventNs == 0L || quietNs >= debounceMs * NS_PER_MS - 2 * NS_PER_MS
        firstUnbuiltNs = 0L
        if (stable) return Decision(true, tEvent, null)
        // Forced by maxWait while events keep coming: build again once they stop.
        firstUnbuiltNs = lastEventNs
        val rearm = (debounceMs * NS_PER_MS - quietNs).coerceAtLeast(0L) / NS_PER_MS + 1
        return Decision(false, tEvent, rearm)
    }

    /** True when no event is waiting for a build. */
    @get:Synchronized
    val idle: Boolean
        get() = firstUnbuiltNs == 0L

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 100L
        const val DEFAULT_MAX_WAIT_MS = 400L
        const val MIN_DEBOUNCE_MS = 30L
        const val MAX_DEBOUNCE_MS = 300L
        const val NS_PER_MS = 1_000_000L
    }
}
