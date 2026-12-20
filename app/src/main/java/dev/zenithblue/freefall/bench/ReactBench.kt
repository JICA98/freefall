package dev.zenithblue.freefall.bench

import android.os.SystemClock
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.act.ActionDispatcher
import dev.zenithblue.freefall.net.Protocol
import dev.zenithblue.freefall.state.ScreenState

/**
 * The built-in reaction benchmark (docs/05-benchmark.md). It only collects timestamps:
 *
 *   t_visible  BenchActivity made TARGET visible (or the WebView page reported it)
 *   t_event    the accessibility service got the first event of the state that shows TARGET
 *   t_ready    that state was built
 *   t_recv     the decider's action arrived (local: DummyExecutor; remote: the `act` frame)
 *   t_exec_end the dispatcher finished the click
 *   t_clicked  the button's own click handler ran
 *
 * All from SystemClock.elapsedRealtimeNanos() on this device. Nothing here invents a number:
 * a trial that does not complete is written with ok=0.
 */
object ReactBench {
    class Run(val id: String, val variant: String, val mode: String, val trials: Int, val debounceMs: Long)

    interface Ui {
        /** A trial finished (or timed out); [done] of [total] so far. Called on any thread. */
        fun onTrial(row: BenchRow, done: Int, total: Int)
        fun onFinished(run: Run, rows: List<BenchRow>)
    }

    const val LOCAL_AID_PREFIX = "bench-"

    @Volatile
    var run: Run? = null
        private set
    private var ui: Ui? = null
    private val rows = ArrayList<BenchRow>()

    private var trial = 0
    private var tVisible = 0L
    private var tEvent = 0L
    private var tReady = 0L
    private var tRecv = 0L
    private var tExecEnd = 0L
    private var tClicked = 0L

    val active: Boolean get() = run != null

    @Synchronized
    fun rowsSnapshot(): List<BenchRow> = ArrayList(rows)

    @Synchronized
    fun start(r: Run, listener: Ui) {
        run = r
        ui = listener
        rows.clear()
        trial = 0
    }

    @Synchronized
    fun abort() {
        run = null
        ui = null
    }

    /** A new trial begins; the target is still hidden. */
    @Synchronized
    fun beginTrial(): Int {
        trial++
        tVisible = 0L
        tEvent = 0L
        tReady = 0L
        tRecv = 0L
        tExecEnd = 0L
        tClicked = 0L
        return trial
    }

    @Synchronized
    fun onVisible(tNs: Long) {
        if (run != null && tVisible == 0L) tVisible = tNs
    }

    /** Called on the build thread for every state that was built. */
    fun onState(state: ScreenState, h: Harness) {
        val batch = synchronized(this) { decideLocked(state) } ?: return
        h.dispatcher.submit(batch)
    }

    /** Records t_event/t_ready when TARGET first shows; returns the local executor's tap, if any. */
    private fun decideLocked(state: ScreenState): ActionDispatcher.Batch? {
        val r = run ?: return null
        if (tVisible == 0L || tReady != 0L) return null
        val action = DummyExecutor.decide(state) ?: return null
        tEvent = state.tEventNs
        tReady = state.tReadyNs
        if (r.mode != "local") return null
        tRecv = SystemClock.elapsedRealtimeNanos()
        return ActionDispatcher.Batch("$LOCAL_AID_PREFIX$trial", state.seq, listOf(action), tRecv)
    }

    /** Remote mode: the controller's `act` frame arrived at [tNs]. */
    @Synchronized
    fun onActReceived(tNs: Long) {
        val r = run ?: return
        if (r.mode == "remote" && tReady != 0L && tRecv == 0L) tRecv = tNs
    }

    fun onActionDone(aid: String, tNs: Long, ok: Boolean) {
        synchronized(this) {
            val r = run ?: return
            if (tRecv == 0L || tExecEnd != 0L) return
            if (r.mode == "local" && aid != "$LOCAL_AID_PREFIX$trial") return
            if (!ok) return
            tExecEnd = tNs
        }
        finishIfComplete()
    }

    /** The target's own click handler ran at [tNs]. */
    fun onClicked(tNs: Long) {
        synchronized(this) {
            if (run == null || tVisible == 0L || tClicked != 0L) return
            tClicked = tNs
        }
        finishIfComplete()
    }

    /** The trial did not complete in time. */
    fun onTimeout() = finish(ok = false)

    private fun finishIfComplete() {
        val complete = synchronized(this) { tClicked != 0L && tExecEnd != 0L }
        if (complete) finish(ok = true)
    }

    private class Finished(val run: Run, val row: BenchRow, val ui: Ui?, val done: Int, val all: List<BenchRow>?)

    private fun finishLocked(ok: Boolean): Finished? {
        val r = run ?: return null
        if (tVisible == 0L && ok) return null
        if (rows.any { it.trial == trial }) return null
        val row = BenchRow(r.id, r.variant, r.mode, trial, r.debounceMs, tVisible, tEvent, tReady, tRecv, tExecEnd, tClicked, ok)
        rows.add(row)
        val listener = ui
        val all = if (rows.size >= r.trials) ArrayList(rows) else null
        if (all != null) {
            run = null
            ui = null
        }
        return Finished(r, row, listener, rows.size, all)
    }

    private fun finish(ok: Boolean) {
        val f = synchronized(this) { finishLocked(ok) } ?: return
        val r = f.run
        val row = f.row
        val h = Harness.instance
        if (h != null) {
            h.latencyLog.append(row)
            h.router.broadcast(
                Protocol.bench(
                    r.id, r.variant, row.trial, row.tVisible, row.tEvent, row.tReady, row.tRecv,
                    row.tExecEnd, row.tClicked, row.ok,
                )
            )
            val total = if (ok) "${(row.tClicked - row.tVisible) / 1_000_000} ms" else "failed"
            h.timeline.add("bench", "${r.id} trial ${row.trial}: $total")
        }
        f.ui?.onTrial(row, f.done, r.trials)
        if (f.all != null) f.ui?.onFinished(r, f.all)
    }
}
