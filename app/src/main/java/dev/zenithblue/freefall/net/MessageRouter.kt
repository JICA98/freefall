package dev.zenithblue.freefall.net

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import dev.zenithblue.freefall.BuildConfig
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.act.ActionDispatcher
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.bench.ReactBench
import dev.zenithblue.freefall.capture.FrameCapture
import dev.zenithblue.freefall.state.RawDump
import dev.zenithblue.freefall.state.StateHub
import dev.zenithblue.freefall.ui.BenchActivity
import kotlin.concurrent.thread

/**
 * Turns protocol messages into calls on the harness, and fans outgoing messages out to
 * every connected controller (the remote one and any local executor).
 */
class MessageRouter(private val h: Harness) {

    fun broadcast(json: String) {
        h.controller.send(json)
        h.local.broadcast(json)
    }

    /** [tRecvNs] must be taken the moment the frame arrived. */
    fun onMessage(text: String, tRecvNs: Long) {
        when (val m = Protocol.parseInbound(text)) {
            is Inbound.Act -> {
                ReactBench.onActReceived(tRecvNs)
                // For the home screen's list of tasks: every action asked for is one step.
                val nowMs = System.currentTimeMillis()
                for (a in m.actions) h.taskLog.onAction(a.name, nowMs)
                if (m.actions.any { it.name == "done" || it.name == "escalate" }) h.settings.taskLog = h.taskLog.save()
                h.dispatcher.submit(ActionDispatcher.Batch(m.aid, m.seq, m.actions, tRecvNs))
            }
            is Inbound.BadAct -> {
                h.timeline.add(tRecvNs, "act", "${m.aid} bad_action: ${m.reason}")
                broadcast(Protocol.actionResult(m.aid, 0, "bad_action", tRecvNs, tRecvNs, tRecvNs, null, h.hub.latestSeq))
            }
            Inbound.GetState -> sendFullState()
            Inbound.DumpRaw -> {
                val latest = h.hub.latest
                if (!BuildConfig.DEBUG) {
                    broadcast(Protocol.error("unknown type dump_raw"))
                } else if (latest == null) {
                    broadcast(Protocol.error("dump_raw: no state yet"))
                } else {
                    broadcast(Protocol.raw(latest.state.seq, RawDump.toJson(latest)))
                    h.timeline.add("net", "raw dump of seq ${latest.state.seq} sent")
                }
            }
            is Inbound.GetFrame -> thread(name = "ff-frame", isDaemon = true) {
                // Our own bar, finger and drawings are taken off the screen for this one frame.
                val frame = h.overlay.hiddenForCapture { FrameCapture.capture(m.maxSide) }
                broadcast(
                    if (frame == null) {
                        Protocol.frameError(m.req, if (FrameCapture.ready) "capture_failed" else "no_consent")
                    } else {
                        Protocol.frame(m.req, frame.jpegB64, frame.w, frame.h, frame.tCaptureNs)
                    }
                )
                h.timeline.add("frame", if (frame == null) "${m.req} failed" else "${m.req} ${frame.w}x${frame.h}")
            }
            is Inbound.Highlight -> {
                val found = h.hub.resolve(m.id, null) as? StateHub.Resolution.Found
                val node = found?.node?.handle as? AccessibilityNodeInfo
                if (node != null) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    h.overlay.highlight(r, m.ms.toLong())
                }
            }
            is Inbound.Say -> h.overlay.say(m.text, m.stream)
            is Inbound.Status -> h.overlay.status(m.text)
            is Inbound.Notice -> h.overlay.notice(m.text, m.ms)
            is Inbound.Draw -> {
                h.overlay.draw(m.items)
                h.timeline.add(tRecvNs, "net", "draw: ${m.items.joinToString(", ") { it.did + " " + it.kind.wire }}")
            }
            is Inbound.Clear -> h.overlay.clear(m.dids)
            is Inbound.Confirm -> h.confirm.onController(m.aid, m.i, m.ok)
            is Inbound.Ask -> thread(name = "ff-ask", isDaemon = true) {
                h.timeline.add(tRecvNs, "ask", "${m.qid}: the planner asks (${m.text.length} characters)")
                // One sheet at a time: while an action waits for its review, the answer is no.
                val outcome = h.ask.ask(m.text, m.ms.toLong(), busy = h.confirm.active)
                broadcast(Protocol.answer(m.qid, outcome.ok, outcome.by))
                h.timeline.add("ask", "${m.qid}: ${if (outcome.ok) "yes" else "no"} (${outcome.by})")
            }
            Inbound.Resume -> {
                // A refused resume is answered by repeating the current state of the agent.
                if (h.arbiter.resumeByController()) {
                    if (h.arbiter.state == AgentState.RUNNING) broadcast(Protocol.resumed(SystemClock.elapsedRealtimeNanos()))
                } else if (h.arbiter.state == AgentState.STOPPED) {
                    broadcast(Protocol.stopped("user"))
                } else {
                    broadcast(Protocol.paused("user", h.arbiter.lastUserActivity))
                }
            }
            Inbound.Stop -> {
                h.ask.cancel()
                h.arbiter.stop("controller")
            }
            is Inbound.BenchStart -> startBench(m)
            is Inbound.Subgoal -> {
                // Work for the on-device executor, from a planner or from a test client.
                if (h.executor.submit(m.sg, m.subgoal, m.goal, m.mode)) {
                    h.timeline.add(tRecvNs, "exec", "subgoal ${m.sg} passed on (${m.subgoal.length} characters)")
                } else {
                    broadcast(Protocol.error("subgoal: no on-device executor runs on this phone (${h.executor.line()})"))
                }
            }
            is Inbound.SubgoalCancel -> {
                if (h.executor.cancel(m.sg)) h.timeline.add(tRecvNs, "exec", "subgoal ${m.sg.ifEmpty { "in work" }} taken back by the controller")
            }
            is Inbound.ExecStep -> {
                h.executor.onStep(m)
                h.latencyLog.appendStep(m)
                h.timeline.add(
                    tRecvNs, "exec",
                    if (m.by == "rule") {
                        "step ${m.step} of ${m.sg}: without the model, total ${m.totalMs} ms" + if (m.ok) "" else " (action refused)"
                    } else {
                        "step ${m.step} of ${m.sg}: ${m.promptTokens} prompt tokens, ${m.cachedTokens} cached, " +
                            "prefill ${m.prefillMs} ms, generate ${m.generateMs} ms, total ${m.totalMs} ms" + if (m.ok) "" else " (action refused)"
                    },
                )
                h.controller.send(m.json)   // a planner may want the numbers too
            }
            is Inbound.ExecEnd -> {
                h.timeline.add(tRecvNs, "exec", "subgoal ${m.sg} is over after ${m.steps} step(s): ${m.result}")
                h.controller.send(Protocol.execEnd(m.sg, m.result, m.text, m.steps))   // a planner waits for this
            }
            is Inbound.ExecStatus -> {
                h.executor.onStatus(m)
                h.controller.send(m.json)
            }
            is Inbound.Invalid -> {
                h.timeline.add(tRecvNs, "net", "ignored message: ${m.reason}")
                broadcast(Protocol.error(m.reason))
            }
        }
    }

    /**
     * Sends the latest full state to everyone, building one first when there is none. While
     * the app knows of changes it has not read yet, that state goes out marked as not stable
     * and the one being read follows ([StateHub.fullNow]).
     */
    fun sendFullState() {
        val json = h.hub.fullNow(h.eventBuffer.idle)
        if (json != null) {
            broadcast(json)
        } else {
            h.hub.requestFull()
            h.service.requestBuild()
        }
    }

    private fun startBench(m: Inbound.BenchStart) {
        try {
            h.arbiter.markSelf(1500)
            h.service.startActivity(
                Intent(h.service, BenchActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(BenchActivity.EXTRA_VARIANT, m.variant)
                    .putExtra(BenchActivity.EXTRA_MODE, m.mode)
                    .putExtra(BenchActivity.EXTRA_N, m.n)
                    .putExtra(BenchActivity.EXTRA_DEBOUNCE, m.debounceMs ?: -1)
            )
            h.timeline.add("bench", "start requested by controller: ${m.variant} ${m.mode} n=${m.n}" +
                    (m.debounceMs?.let { " debounce=${it}ms" } ?: ""))
        } catch (e: Exception) {
            broadcast(Protocol.error("bench_start failed"))
        }
    }
}
