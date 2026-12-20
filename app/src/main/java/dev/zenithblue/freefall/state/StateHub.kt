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

    @Synchronized
    fun publish(built: BuiltState): Sent {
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
    }
}
