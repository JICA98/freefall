package dev.zenithblue.freefall.state

import dev.zenithblue.freefall.net.Protocol
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/** One finished build, whether or not it was sent. */
data class BuildTick(val seq: Long, val stable: Boolean, val tReadyNs: Long)

/**
 * Holds the latest and the previous state, decides between `state`, `diff` or nothing,
 * and resolves element ids back to live nodes. Pure Kotlin.
 */
class StateHub(private val send: (String) -> Unit) {

    enum class Sent { NONE, FULL, DIFF }

    sealed class Resolution {
        class Found(val node: RawNode, val state: BuiltState) : Resolution()
        object Stale : Resolution()
    }

    @Volatile
    var latest: BuiltState? = null
        private set

    @Volatile
    var previous: BuiltState? = null
        private set

    private var forceFull = true

    // What the build thread is at, for [fullNow]: a walk under way, or a second look that is due
    // because an app window had no content yet (Relook).
    private var building = false
    private var lookPending = false

    private val _ticks = MutableSharedFlow<BuildTick>(
        replay = 1, extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits once per build. Used to wait for "the next stable state". */
    val ticks: SharedFlow<BuildTick> get() = _ticks

    @Volatile
    var lastTick: BuildTick? = null
        private set

    /** The seq the next sent state will carry. */
    @Synchronized
    fun nextSeq(): Long = (latest?.state?.seq ?: 0L) + 1L

    val latestSeq: Long get() = latest?.state?.seq ?: 0L

    /** The next published build goes out as a full `state` (new connection, `get_state`). */
    @Synchronized
    fun requestFull() {
        forceFull = true
    }

    /** Full `state` JSON of the latest state, or null before the first build. */
    fun latestFullJson(): String? = latest?.let { Protocol.state(it.state) }

    /** The build thread starts to read the screen. */
    @Synchronized
    fun buildStarted() {
        building = true
    }

    /** A build ended without publishing (it failed). */
    @Synchronized
    fun buildEnded() {
        building = false
    }

    /**
     * The answer to `get_state`, or null before the first build.
     *
     * The latest state is the screen only while nothing waits to be read. When an event has
     * come since it was built ([idle] false), a walk is under way, or an app window had no
     * content yet and is about to be looked at again, the screen is probably another one by
     * now: an app that was just opened, a page a tap leads to. Whoever asks then gets the
     * latest state marked as not stable, and the state that is being read follows in full as
     * soon as it is there. A controller that acts on stable states (the on-device executor's
     * loop) so never decides on a screen the app itself knows to be old.
     */
    @Synchronized
    fun fullNow(idle: Boolean): String? {
        val l = latest ?: return null
        if (idle && !building && !lookPending) return Protocol.state(l.state)
        forceFull = true
        return Protocol.state(l.state.copy(stable = false))
    }

    /**
     * @param lookAgain the walk found an app window without content, and the screen will be
     *   read again by itself
     */
    @Synchronized
    fun publish(built: BuiltState, lookAgain: Boolean = false): Sent {
        building = false
        lookPending = lookAgain
        val prev = latest
        val cur = built.state
        val sent: Sent
        if (prev == null || forceFull || StateDiff.needsFull(prev.state, cur)) {
            accept(built)
            send(Protocol.state(cur))
            sent = Sent.FULL
        } else {
            val d = StateDiff.compute(prev.state, cur)
            if (d.isEmpty && prev.state.stable == cur.stable && prev.state.loading == cur.loading) {
                // Same screen: keep the seq, refresh the live node handles only.
                latest = built.withState(prev.state)
                sent = Sent.NONE
            } else if (d.tooLarge) {
                accept(built)
                send(Protocol.state(cur))
                sent = Sent.FULL
            } else {
                accept(built)
                send(Protocol.diff(cur, prev.state.seq, d))
                sent = Sent.DIFF
            }
        }
        val tick = BuildTick(latestSeq, cur.stable, cur.tReadyNs)
        lastTick = tick
        _ticks.tryEmit(tick)
        return sent
    }

    private fun accept(built: BuiltState) {
        previous = latest
        latest = built
        forceFull = false
    }

    /**
     * Ids must resolve in the latest or the previous state. When the controller says which
     * state it decided on ([seqHint]) and that is the previous one, look there first.
     */
    fun resolve(id: String, seqHint: Long?): Resolution {
        val l = latest ?: return Resolution.Stale
        val p = previous
        val first = if (seqHint != null && p != null && p.state.seq == seqHint) p else l
        val second = if (first === l) p else l
        first.handles[id]?.let { return Resolution.Found(it, first) }
        if (second != null) {
            val node = second.handles[id]
            if (node != null) return Resolution.Found(node, second)
        }
        return Resolution.Stale
    }

    @Synchronized
    fun clear() {
        latest = null
        previous = null
        forceFull = true
        building = false
        lookPending = false
    }
}
