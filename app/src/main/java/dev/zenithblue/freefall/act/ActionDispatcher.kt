package dev.zenithblue.freefall.act

import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.arbiter.TouchArbiter
import dev.zenithblue.freefall.bench.ReactBench
import dev.zenithblue.freefall.net.Protocol
import dev.zenithblue.freefall.safety.ConfirmCoordinator
import dev.zenithblue.freefall.safety.Verdict
import dev.zenithblue.freefall.state.BuiltState
import dev.zenithblue.freefall.state.RawNode
import dev.zenithblue.freefall.state.ScreenStateBuilder
import dev.zenithblue.freefall.state.StateHub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs action batches one after the other on its own thread (spec 03 §6):
 * agent state check, target lookup, safety gate, execute, wait for the screen to settle,
 * report one `action_result` per action, stop the batch at the first failure.
 */
class ActionDispatcher(private val h: Harness) {

    class Batch(val aid: String, val seq: Long?, val actions: List<Action>, val tRecvNs: Long)

    private class Outcome(
        val err: String?,
        val pointerX: Float = -1f,
        val pointerY: Float = -1f,
        /** Only for an `open_app` by name that matched no app or several. */
        val candidates: List<AppEntry>? = null,
    )

    private val thread = HandlerThread("ff-act").apply { start() }
    private val scope = CoroutineScope(SupervisorJob() + Handler(thread.looper).asCoroutineDispatcher())
    private val queue = Channel<Batch>(Channel.UNLIMITED)

    @Volatile
    private var current: Job? = null

    /** True while the action in flight injects touches. Act thread only. */
    private var usedGesture = false

    init {
        scope.launch {
            for (batch in queue) {
                val job = launch { run(batch) }
                current = job
                job.join()
                current = null
            }
        }
    }

    fun submit(batch: Batch) {
        queue.trySend(batch)
    }

    /** Drops everything queued and cancels the action in flight ([reason] = paused or stopped). */
    fun cancelAll(reason: String) {
        while (true) {
            val dropped = queue.tryReceive().getOrNull() ?: break
            val now = now()
            h.router.broadcast(Protocol.actionResult(dropped.aid, 0, reason, dropped.tRecvNs, now, now, null, h.hub.latestSeq))
        }
        current?.cancel(CancellationException(reason))
    }

    fun shutdown() {
        scope.cancel()
        thread.quitSafely()
    }

    private fun now(): Long = SystemClock.elapsedRealtimeNanos()

    /**
     * How long after a device action accessibility events are taken for its own echo, not for
     * the user. The spec's 300 ms was far too short on a real screen: on the API 34 emulator the
     * screen a tap opened reported itself 1.0 s later, and search results scrolled 1.5 s after
     * the text was typed. So every device action holds for the full cap. A real touch is not
     * affected: the touch watcher sees it at once.
     */
    private fun holdMsFor(@Suppress("UNUSED_PARAMETER") action: Action): Long = TouchArbiter.LAUNCH_HOLD_MS

    private fun stateError(): String? = when (h.arbiter.state) {
        AgentState.RUNNING -> null
        AgentState.PAUSED_BY_USER -> "paused"
        AgentState.STOPPED -> "stopped"
    }

    private suspend fun run(batch: Batch) {
        for ((i, action) in batch.actions.withIndex()) {
            var tStart = now()
            var tEnd = tStart
            var settled: Long? = null
            var outcome = Outcome(null)
            var started = false
            var verdict = ""
            try {
                val gate = prepare(batch, i, action)
                verdict = gate.verdict
                if (gate.err != null) {
                    outcome = Outcome(gate.err, candidates = gate.candidates)
                } else {
                    // The finger shows what is about to happen (docs/08 §3). The call only posts
                    // to the main thread; it asks for a wait at the Deliberate speed alone.
                    val size = h.service.displaySize()
                    val fingerWait = h.overlay.onAction(gate.action ?: action, gate.target, size.width, size.height)
                    if (fingerWait > 0) delay(fingerWait)
                    tStart = now()
                    usedGesture = false
                    if (action.touchesDevice) {
                        h.arbiter.actionStarted(tStart, false)
                        started = true
                    }
                    outcome = execute(gate.action ?: action, gate.target)
                    tEnd = now()
                    if (started) {
                        h.arbiter.actionEnded(tEnd, usedGesture, holdMsFor(action))
                        started = false
                        if (outcome.err == null) {
                            settled = awaitNextStable(tStart, tEnd)
                            if (settled != null) h.arbiter.actionSettled(settled)
                        }
                    }
                }
            } catch (e: CancellationException) {
                // Paused or stopped in the middle of this action: report it, drop the rest.
                val tCancel = now()
                if (started) h.arbiter.actionEnded(tCancel, usedGesture)
                val err = stateError() ?: "paused"
                withContext(NonCancellable) { report(batch, i, action, Outcome(err), tStart, tCancel, null, verdict) }
                throw e
            }
            report(batch, i, action, outcome, tStart, tEnd, settled, verdict)
            if (outcome.err != null) return
        }
    }

    private fun report(
        batch: Batch,
        i: Int,
        action: Action,
        o: Outcome,
        tStart: Long,
        tEnd: Long,
        settled: Long?,
        verdict: String,
    ) {
        h.router.broadcast(
            Protocol.actionResult(
                batch.aid, i, o.err, batch.tRecvNs, tStart, tEnd, settled, h.hub.latestSeq,
                o.candidates?.map { it.label to it.pkg },
            )
        )
        ReactBench.onActionDone(batch.aid, tEnd, o.err == null)
        val ms = (tEnd - batch.tRecvNs) / 1_000_000
        // One line per action, with the safety decision (spec 03 §8: log every decision).
        val safety = if (verdict.isEmpty()) "" else " $verdict"
        h.timeline.add(tEnd, "act", "${batch.aid}[$i] ${action.name}$safety ${o.err ?: "ok"} ${ms}ms")
        if (o.err == null && action.touchesDevice) {
            h.overlay.setLatency(ms)
            if (o.pointerX >= 0f) h.overlay.pointer(o.pointerX, o.pointerY)
        }
    }

    // ---- before executing --------------------------------------------------------------

    /** [verdict] is the safety decision for the timeline: ALLOW, CONFIRM:<word> or BLOCK:<reason>. */
    private class Gate(
        val err: String?,
        val target: RawNode?,
        val verdict: String = "",
        /** The action to run when it differs from what was sent: an `open_app` with its app looked up. */
        val action: Action? = null,
        val candidates: List<AppEntry>? = null,
    )

    private sealed class AppLookup {
        class Ok(val action: Action.OpenApp) : AppLookup()
        class Unclear(val candidates: List<AppEntry>) : AppLookup()
        object Missing : AppLookup()
    }

    /** Every launcher entry on the phone, with the label the user sees. */
    private fun launchableApps(): List<AppEntry> = try {
        val pm = h.service.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        pm.queryIntentActivities(launcher, 0).map {
            AppEntry(it.loadLabel(pm).toString().trim(), it.activityInfo.packageName, it.activityInfo.name)
        }
    } catch (e: Exception) {
        emptyList()
    }

    /** Turns the app of an `open_app` into a package, so the safety gate sees what will open. */
    private fun lookUpApp(a: Action.OpenApp): AppLookup {
        if (a.label == null) {
            if (h.service.packageManager.getLaunchIntentForPackage(a.pkg) != null) return AppLookup.Ok(a)
            // It looks like a package name but no app is installed under it. An app can be
            // called "Booking.com", so try it as a name before giving up.
            val m = AppResolver.resolve(a.pkg, launchableApps())
            return if (m is AppMatch.One) AppLookup.Ok(Action.OpenApp(m.app.pkg, a.pkg, m.app.activity)) else AppLookup.Missing
        }
        return when (val m = AppResolver.resolve(a.label, launchableApps())) {
            is AppMatch.One -> AppLookup.Ok(Action.OpenApp(m.app.pkg, a.label, m.app.activity))
            is AppMatch.Many -> AppLookup.Unclear(m.candidates)
            is AppMatch.None -> AppLookup.Unclear(m.similar)
        }
    }

    /** Agent state, target lookup and the safety gate. */
    private suspend fun prepare(batch: Batch, i: Int, action: Action): Gate {
        stateError()?.let { return Gate(it, null) }
        val latest = h.hub.latest
        @Suppress("NAME_SHADOWING")
        val action: Action = if (action is Action.OpenApp) {
            when (val found = lookUpApp(action)) {
                is AppLookup.Ok -> {
                    if (found.action.label != null) {
                        h.timeline.add("act", "${batch.aid}[$i] open_app “${found.action.label.take(40)}” is ${found.action.pkg}")
                    }
                    found.action
                }
                is AppLookup.Unclear -> return Gate("bad_action", null, candidates = found.candidates)
                AppLookup.Missing -> return Gate("not_found", null)
            }
        } else {
            action
        }
        val target: RawNode? = when (action) {
            is Action.Tap -> targetOf(action.target, batch.seq, latest) ?: return staleOrNone(action.target)
            is Action.LongPress -> targetOf(action.target, batch.seq, latest) ?: return staleOrNone(action.target)
            is Action.Type ->
                if (action.id != null) resolve(action.id, batch.seq) ?: return Gate("stale_id", null)
                else focusedEditable(latest)
            is Action.Scroll ->
                if (action.id != null) resolve(action.id, batch.seq) ?: return Gate("stale_id", null) else null
            is Action.Key -> if (action.key == KeyName.ENTER) focusedEditable(latest) else null
            else -> null
        }
        val verdict = h.safety.check(action, target, latest?.state?.pkg.orEmpty())
        return when (verdict) {
            Verdict.Allow -> Gate(null, target, if (action.touchesDevice) "ALLOW" else "", action)
            is Verdict.Block -> Gate("blocked:${verdict.reason}", target, "BLOCK:${verdict.reason}")
            is Verdict.Confirm -> {
                val decision = "CONFIRM:${verdict.reason}"
                val targetId = when (action) {
                    is Action.Tap -> (action.target as? Target.Id)?.id
                    is Action.LongPress -> (action.target as? Target.Id)?.id
                    is Action.Type -> action.id
                    else -> null
                }
                h.router.broadcast(Protocol.confirmNeeded(batch.aid, i, verdict.reason, targetId, verdict.text))
                val result = h.confirm.request(batch.aid, i, verdict.reason, verdict.text)
                h.timeline.add("safety", "${batch.aid}[$i] confirm ${verdict.reason}: ${result.name.lowercase()}")
                when (result) {
                    ConfirmCoordinator.Outcome.PROCEED -> Gate(stateError(), target, decision, action)
                    ConfirmCoordinator.Outcome.CANCELLED_BY_USER -> Gate("cancelled_by_user", target, decision)
                    ConfirmCoordinator.Outcome.DENIED_BY_CONTROLLER -> Gate("blocked:denied", target, decision)
                    ConfirmCoordinator.Outcome.TIMEOUT -> Gate("timeout", target, decision)
                }
            }
        }
    }

    private fun staleOrNone(t: Target): Gate = if (t is Target.Id) Gate("stale_id", null) else Gate(null, null)

    private fun resolve(id: String, seq: Long?): RawNode? =
        (h.hub.resolve(id, seq) as? StateHub.Resolution.Found)?.node

    private fun targetOf(t: Target, seq: Long?, latest: BuiltState?): RawNode? = when (t) {
        is Target.Id -> resolve(t.id, seq)
        is Target.Point -> if (latest == null) null else hitTest(latest, t.x, t.y)
    }

    // ---- executing ---------------------------------------------------------------------

    private suspend fun execute(action: Action, target: RawNode?): Outcome = when (action) {
        is Action.Tap -> press(action.target, target, long = false)
        is Action.LongPress -> press(action.target, target, long = true)
        is Action.Type -> type(action, target)
        is Action.Scroll -> scroll(action, target)
        is Action.Swipe -> {
            val size = h.service.displaySize()
            gesture()
            val ok = GestureHelper.swipe(
                h.service, px(action.x1, size.width), px(action.y1, size.height),
                px(action.x2, size.width), px(action.y2, size.height), action.ms.toLong(),
            )
            if (ok) Outcome(null, px(action.x2, size.width), px(action.y2, size.height)) else Outcome("gesture_cancelled")
        }
        is Action.Key -> key(action.key, target)
        is Action.OpenApp -> openApp(action)
        is Action.OpenUrl -> openUrl(action.url)
        is Action.WaitMs -> {
            delay(action.ms.toLong())
            Outcome(null)
        }
        Action.WaitStable -> waitStable()
        is Action.Done -> {
            h.timeline.add("act", "done: ${action.result.take(80)}")
            Outcome(null)
        }
        is Action.Escalate -> {
            h.timeline.add("act", "escalate: ${action.reason.take(80)}")
            Outcome(null)
        }
    }

    /**
     * Marks the action in flight as one the touch watcher will see (an injected gesture, or an
     * accessibility click), so the arbiter can mask it.
     */
    private fun gesture() {
        usedGesture = true
        h.arbiter.actionStarted(now(), true)
    }

    private suspend fun press(t: Target, target: RawNode?, long: Boolean): Outcome {
        val duration = if (long) GestureHelper.LONG_PRESS_MS else GestureHelper.TAP_MS
        if (t is Target.Point) {
            val size = h.service.displaySize()
            val x = px(t.x, size.width)
            val y = px(t.y, size.height)
            gesture()
            return if (GestureHelper.tap(h.service, x, y, duration)) Outcome(null, x, y) else Outcome("gesture_cancelled")
        }
        val node = live(target) ?: return Outcome("not_found")
        if (!node.isEnabled) return Outcome("not_actionable")
        val r = Rect()
        node.getBoundsInScreen(r)
        val cx = r.exactCenterX()
        val cy = r.exactCenterY()
        val actionId = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        val clickable = climb(node) { if (long) it.isLongClickable else it.isClickable }
        if (clickable != null) {
            // For an accessibility click the system sends ACTION_OUTSIDE to every window above
            // the target that watches outside touches (so popups can close). Our 1×1 touch
            // watcher is such a window, so without this mask every click of ours would look
            // like the user's finger. Seen on an API 34 emulator; see docs/DEVIATIONS.md.
            gesture()
            if (clickable.performAction(actionId)) return Outcome(null, cx, cy)
        }
        if (r.isEmpty) return Outcome("not_actionable")
        gesture()
        return if (GestureHelper.tap(h.service, cx, cy, duration)) Outcome(null, cx, cy) else Outcome("gesture_cancelled")
    }

    private suspend fun type(action: Action.Type, target: RawNode?): Outcome {
        val node = live(target)
            ?: (if (action.id == null) h.service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) else null)
            ?: return Outcome("not_found")
        if (!node.isEditable || !node.isEnabled) return Outcome("not_actionable")
        if (node.isPassword) return Outcome("blocked:password")
        var focusedNow = false
        if (!node.isFocused) focusedNow = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text)
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return Outcome("not_actionable")
        val r = Rect()
        node.getBoundsInScreen(r)
        if (action.submit) {
            if (focusedNow) delay(80) // give the keyboard a moment to attach to the field
            if (!imeEnter(node)) return Outcome("not_actionable")
        }
        return Outcome(null, r.exactCenterX(), r.exactCenterY())
    }

    private fun imeEnter(node: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        return node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    private suspend fun scroll(action: Action.Scroll, target: RawNode?): Outcome {
        val raw = target ?: h.hub.latest?.let { largestScrollable(it) }
        val node = live(raw)
        if (action.id != null && node == null) return Outcome("not_found")
        val size = h.service.displaySize()
        val r = Rect(0, 0, size.width, size.height)
        if (node != null) {
            val forward = action.dir == Dir.DOWN || action.dir == Dir.RIGHT
            val directional = when (action.dir) {
                Dir.DOWN -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
                Dir.UP -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
                Dir.LEFT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
                Dir.RIGHT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
            }
            val generic = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            val supported = node.actionList
            if (supported.contains(directional) && node.performAction(directional.id)) return Outcome(null)
            if (node.isScrollable && node.performAction(generic)) return Outcome(null)
            node.getBoundsInScreen(r)
            if (r.isEmpty) return Outcome("not_actionable")
        }
        // Fallback: a swipe across the node, or across the middle of the screen.
        val cx = r.exactCenterX()
        val cy = r.exactCenterY()
        val dx = r.width() * 0.3f
        val dy = r.height() * 0.3f
        gesture()
        val ok = when (action.dir) {
            Dir.DOWN -> GestureHelper.swipe(h.service, cx, cy + dy, cx, cy - dy, SCROLL_SWIPE_MS)
            Dir.UP -> GestureHelper.swipe(h.service, cx, cy - dy, cx, cy + dy, SCROLL_SWIPE_MS)
            Dir.RIGHT -> GestureHelper.swipe(h.service, cx + dx, cy, cx - dx, cy, SCROLL_SWIPE_MS)
            Dir.LEFT -> GestureHelper.swipe(h.service, cx - dx, cy, cx + dx, cy, SCROLL_SWIPE_MS)
        }
        return if (ok) Outcome(null) else Outcome("gesture_cancelled")
    }

    private fun key(key: KeyName, focused: RawNode?): Outcome {
        val global = when (key) {
            KeyName.BACK -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
            KeyName.HOME -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
            KeyName.RECENTS -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
            KeyName.NOTIFICATIONS -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            KeyName.QUICK_SETTINGS -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            KeyName.ENTER -> -1
        }
        if (global >= 0) return if (h.service.performGlobalAction(global)) Outcome(null) else Outcome("not_actionable")
        val node = live(focused) ?: h.service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return Outcome("not_found")
        return if (imeEnter(node)) Outcome(null) else Outcome("not_actionable")
    }

    private fun openApp(app: Action.OpenApp): Outcome {
        // By name: the launcher entry that carries the name. By package: the app's default entry.
        val intent = if (app.activity != null) {
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(app.pkg, app.activity)
                .addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } else {
            h.service.packageManager.getLaunchIntentForPackage(app.pkg) ?: return Outcome("not_found")
        }
        return try {
            h.service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Outcome(null)
        } catch (e: Exception) {
            Outcome("not_actionable")
        }
    }

    private fun openUrl(url: String): Outcome = try {
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            Outcome("bad_action")
        } else {
            h.service.startActivity(
                Intent(Intent.ACTION_VIEW, uri)
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            Outcome(null)
        }
    } catch (e: Exception) {
        Outcome("not_actionable")
    }

    private suspend fun waitStable(): Outcome {
        val start = now()
        val last = h.hub.lastTick
        if (h.eventBuffer.idle && (last == null || last.stable)) return Outcome(null)
        val tick = withTimeoutOrNull(WAIT_STABLE_TIMEOUT_MS) {
            h.hub.ticks.first { it.stable && it.tReadyNs >= start }
        }
        return if (tick != null) Outcome(null) else Outcome("timeout")
    }

    /**
     * The first stable state built after the action, or null when the action caused no
     * accessibility event at all (nothing to wait for) or the screen never settled in time.
     */
    private suspend fun awaitNextStable(tStartNs: Long, tEndNs: Long): Long? {
        val quick = withTimeoutOrNull(NO_EVENT_GRACE_MS) {
            h.hub.ticks.first { it.stable && it.tReadyNs > tEndNs }
        }
        if (quick != null) return quick.tReadyNs
        if (h.eventBuffer.lastEventNs < tStartNs) return null
        return withTimeoutOrNull(SETTLE_TIMEOUT_MS - NO_EVENT_GRACE_MS) {
            h.hub.ticks.first { it.stable && it.tReadyNs > tEndNs }
        }?.tReadyNs
    }

    // ---- helpers -----------------------------------------------------------------------

    /** The live node behind a snapshot node, refreshed; null when it is gone from the screen. */
    private fun live(raw: RawNode?): AccessibilityNodeInfo? {
        val node = raw?.handle as? AccessibilityNodeInfo ?: return null
        return try {
            if (node.refresh()) node else null
        } catch (e: Exception) {
            null
        }
    }

    /** The node itself or the nearest ancestor (at most 3 levels up) that passes [test]. */
    private fun climb(node: AccessibilityNodeInfo, test: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops <= MAX_CLIMB) {
            if (test(n)) return n
            n = try {
                n.parent
            } catch (e: Exception) {
                null
            }
            hops++
        }
        return null
    }

    private fun px(norm: Int, size: Int): Float = norm * size / 1000f

    companion object {
        const val MAX_CLIMB = 3
        const val SCROLL_SWIPE_MS = 250L
        const val NO_EVENT_GRACE_MS = 300L
        const val SETTLE_TIMEOUT_MS = 2000L
        const val WAIT_STABLE_TIMEOUT_MS = 5000L

        /** Deepest visible node under a point given in 0–1000 units; topmost window first. */
        fun hitTest(state: BuiltState, xNorm: Int, yNorm: Int): RawNode? {
            val x = xNorm * state.screenW / 1000
            val y = yNorm * state.screenH / 1000
            for (w in state.windows) {
                var best: RawNode? = null
                val stack = ArrayDeque<RawNode>()
                stack.addLast(w.root)
                while (stack.isNotEmpty()) {
                    val n = stack.removeLast()
                    if (!n.visible || x < n.left || x >= n.right || y < n.top || y >= n.bottom) continue
                    val b = best
                    if (b == null || n.area <= b.area) best = n
                    for (c in n.children) stack.addLast(c)
                }
                if (best != null) return best
            }
            return null
        }

        fun focusedEditable(state: BuiltState?): RawNode? {
            if (state == null) return null
            for (w in state.windows) {
                val stack = ArrayDeque<RawNode>()
                stack.addLast(w.root)
                while (stack.isNotEmpty()) {
                    val n = stack.removeLast()
                    if (!n.visible) continue
                    if (n.focused && n.editable) return n
                    for (c in n.children) stack.addLast(c)
                }
            }
            return null
        }

        fun largestScrollable(state: BuiltState): RawNode? {
            var best: RawNode? = null
            for (w in state.windows) {
                val stack = ArrayDeque<RawNode>()
                stack.addLast(w.root)
                while (stack.isNotEmpty()) {
                    val n = stack.removeLast()
                    if (!n.visible) continue
                    val b = best
                    if (n.scrollable && (b == null || n.area > b.area)) best = n
                    for (c in n.children) stack.addLast(c)
                }
            }
            return best
        }

        /** The label shown for a confirm request. */
        fun labelOf(raw: RawNode?): String = if (raw == null) "" else ScreenStateBuilder.visibleLabel(raw)
    }
}
