package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.state.ScreenState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The on-device executor as a protocol client (docs/09 §3, docs/07: "talking to M1's
 * LocalServer"). It is told a subgoal, looks at each settled screen, asks the model for the
 * next actions and sends them as an ordinary `act`. It knows nothing of the dispatcher: what
 * it sends goes through the same safety gate and the same touch arbiter as a remote
 * controller's actions.
 *
 * A step that names what it is about ("Open Display", "Turn on Dark theme") is first tried
 * without the model ([NamedStep]); the model takes over where that cannot tell. Either way the
 * loop ends a step that goes in circles, that backs out of the app it started in, or that
 * takes too many decisions, and says why (DEVIATIONS items 92 and 93).
 *
 * Two threads use it: the socket's reader calls [onMessage], and the model's thread sits in
 * [runSteps]. Plain Kotlin; the model is behind [ExecEngine], so tests run it with a fake.
 *
 * @param rules whether named steps are tried without the model; a `subgoal` with
 *   `"mode":"model"` switches that off for itself
 * @param pause waits on the model's thread; tests do not wait
 * @param afterActMs how long the screen gets to show what an action did, before the screen
 *   as it was is taken for the result ([AFTER_ACT_MS]; tests that are not about this use 0)
 */
class ExecutorLoop(
    private val engine: ExecEngine,
    private val send: (String) -> Unit,
    private val nowNs: () -> Long,
    private val rules: Boolean = true,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val afterActMs: Long = AFTER_ACT_MS,
) {
    private class Task(val sg: String, val subgoal: String, val goal: String, var named: NamedStep?) {
        val last = ArrayList<JsonElement>()
        var steps = 0
        var modelSteps = 0
        var sameCount = 0
        var lastOutput = ""
        var lastSeq = -1L

        /** The app in front when the step began. */
        var startPkg = ""

        /** The model pressed back or home on a screen of this app; "" when it did not. */
        var keyedIn = ""
        var keyed = ""

        /** How often the model gave an answer on a screen: (screen, answer) → times. */
        val seen = HashMap<String, Int>()
        var lastPrint = ""
        var emptyWaits = 0

        /**
         * An action is answered before the screen it leads to is reported: a tap answers in
         * milliseconds, the page it opens follows some hundred later. A screen that still has
         * this print is therefore not decided on until [heldUntilNs]; "" when nothing is held.
         */
        var heldPrint = ""
        var heldUntilNs = 0L
        var heldAsked = false
        var startHeld = false

        /** Whether this step is one the rules read at all ([NamedStep.parse]). */
        val ruled = named != null

        /** Screens the rules have looked at and left to the model: they are not asked there again. */
        val ruledOut = HashSet<String>()

        /** How often the rules have started on a new stretch of screens. */
        var ruleTurns = 1

        /** Pages whose list was looked through without finding the name. */
        var notHere = 0
    }

    private class Pending(
        val task: Task,
        val aid: String,
        val count: Int,
        val ends: Boolean,
        /** "done" or "escalate" with its text when [ends]. */
        val end: String,
        val endText: String,
        val state: ScreenState,
        val result: ExecResult,
        val tDecidedNs: Long,
        val output: String,
        /** Who decided: "model" or "rule". */
        val by: String,
    )

    private val lock = Object()
    private var task: Task? = null
    private var state: ScreenState? = null
    private var fresh = false          // [state] has not been used for a step yet
    private var asked = false          // a get_state is on its way
    private var paused = false
    private var pending: Pending? = null
    private var closed = false
    private var aidCounter = 0

    /** How many steps the model has decided since the loop started. */
    @Volatile
    var stepsRun = 0
        private set

    /** A message from the app. Never blocks on the model. */
    fun onMessage(text: String) {
        val m = try {
            Json.parseToJsonElement(text) as? JsonObject ?: return
        } catch (e: Exception) {
            return
        }
        synchronized(lock) {
            when (str(m, "type")) {
                "subgoal" -> {
                    val subgoal = str(m, "subgoal").trim()
                    if (subgoal.isEmpty()) return
                    engine.cancel()   // a step for the old subgoal is worth nothing now
                    task?.let { end(it, "replaced", "") }
                    val named = if (rules && str(m, "mode") != "model") NamedStep.parse(subgoal) else null
                    task = Task(str(m, "sg").ifEmpty { "sg" }, subgoal, str(m, "goal").trim().ifEmpty { subgoal }, named)
                    pending = null
                    askForState()
                }
                "subgoal_cancel" -> {
                    // The planner takes the step back (it waited long enough, or the user took over).
                    val t = task ?: return
                    val sg = str(m, "sg")
                    if (sg.isNotEmpty() && sg != t.sg) return
                    engine.cancel()
                    pending = null
                    task = null
                    end(t, "cancelled", "")
                }
                "state" -> {
                    val s = StateJson.parse(m) ?: return
                    state = s
                    fresh = true
                    asked = false
                    lock.notifyAll()
                }
                "diff" -> {
                    // A diff is not applied here. When it says the screen has settled, the whole
                    // screen is asked for: one more message on loopback, and no second copy of
                    // the diff rules that could drift from the app's.
                    fresh = false
                    if (task != null && !paused && pending == null && bool(m, "stable") && !bool(m, "loading")) askForState()
                }
                "action_result" -> onResult(m)
                "paused" -> {
                    paused = true
                    pending = null   // the app dropped what was queued
                    engine.cancel()
                }
                "stopped" -> {
                    paused = true
                    pending = null
                    task?.let { end(it, "stopped", "") }
                    task = null
                    engine.cancel()
                }
                "resumed" -> {
                    paused = false
                    if (task != null) askForState()
                }
            }
        }
    }

    /** The model's thread lives here until [close]. */
    fun runSteps() {
        while (true) {
            val t: Task
            val s: ScreenState
            synchronized(lock) {
                while (!closed) {
                    if (!ready()) {
                        lock.wait()
                        continue
                    }
                    // Ready, but maybe still the screen from before the last action.
                    val now = task!!
                    if (now.heldPrint.isEmpty() || NamedStep.fingerprint(state!!) != now.heldPrint) break
                    val left = heldFor(now, state!!)
                    if (left > 0) {
                        lock.wait(left)
                        continue
                    }
                    if (now.heldAsked) break
                    // The time is over and it is still the old screen. One more look before it is
                    // taken for the result: the app answers with a stable screen only when it has
                    // nothing left to read (docs/04, get_state), so a page that is still being
                    // read on a slow phone is waited for, and a tap that did nothing costs no more.
                    now.heldAsked = true
                    fresh = false
                    askForState()
                }
                if (closed) return
                t = task!!
                s = state!!
                fresh = false
                t.heldPrint = ""
            }
            step(t, s)
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
        engine.cancel()
    }

    private fun ready(): Boolean {
        val s = state ?: return false
        return task != null && !paused && pending == null && fresh && s.stable && !s.loading
    }

    /** Milliseconds this screen is still to be kept back as "what was there before the action"; 0 = decide. */
    private fun heldFor(t: Task, s: ScreenState): Long {
        if (t.heldPrint.isEmpty() || NamedStep.fingerprint(s) != t.heldPrint) return 0
        return ((t.heldUntilNs - System.nanoTime()) / 1_000_000).coerceAtLeast(0)
    }

    private fun askForState() {
        if (asked) return
        asked = true
        send("""{"v":1,"type":"get_state"}""")
    }

    private fun step(t: Task, s: ScreenState) {
        // A window that is listed before it has content gives a state with nothing in it
        // (DEVIATIONS item 85). Nothing can be decided on that: look again in a moment.
        if (s.nodes.isEmpty() && t.emptyWaits < MAX_EMPTY_WAITS) {
            t.emptyWaits++
            pause(EMPTY_WAIT_MS)
            synchronized(lock) { if (!closed && task === t && !paused && pending == null) askForState() }
            return
        }
        val print = NamedStep.fingerprint(s)
        if (t.startPkg.isEmpty()) t.startPkg = s.pkg

        // The model went back, or home, and that took it out of the app the step began in.
        if (t.keyed.isNotEmpty() && s.pkg.isNotEmpty()) {
            val left = s.pkg != t.startPkg && s.pkg != t.keyedIn
            val key = t.keyed
            t.keyed = ""
            if (left) {
                byRule(t, s, print, null, "it pressed $key and left the app the step began in (${t.startPkg})")
                return
            }
        }

        // A step that names its thing: plain code first.
        val named = t.named
        if (named != null && !t.startHeld && named.decisions == 0 && NamedStep.homeApp(s.pkg) && afterActMs > 0) {
            // The step begins on the home screen: an app the planner has just opened may still
            // be on its way. Give it the time an action gets before taking this for the screen.
            t.startHeld = true
            synchronized(lock) {
                if (closed || task !== t) return
                t.heldPrint = print
                t.heldAsked = false
                t.heldUntilNs = System.nanoTime() + afterActMs * 1_000_000
                fresh = true
                lock.notifyAll()
            }
            return
        }
        // After the model has had its turn, the rules look again on a screen they have not
        // seen: the model says where to go ("back"), the rules find the name there.
        var rule = named
        if (rule == null && t.ruled && print !in t.ruledOut && t.ruleTurns < MAX_RULE_TURNS) {
            rule = NamedStep.parse(t.subgoal)
            t.named = rule
            t.ruleTurns++
        }
        if (rule != null) {
            val d = rule.next(s)
            when (d) {
                is NamedStep.Decision.Act -> { byRule(t, s, print, d.actions, null); return }
                NamedStep.Decision.Done -> { byRule(t, s, print, buildJsonArray { add(buildJsonObject { put("done", t.subgoal) }) }, null); return }
                is NamedStep.Decision.GiveUp -> { byRule(t, s, print, null, d.why); return }
                is NamedStep.Decision.NotHere -> {
                    // Not on this page. Once, the model may know where else; a second page without it is the end.
                    if (++t.notHere >= MAX_NOT_HERE) { byRule(t, s, print, null, d.why + ", and so was the page before"); return }
                }
                NamedStep.Decision.Pass -> Unit
            }
            // The model's turn on this screen.
            t.ruledOut.addAll(rule.visited)
            t.named = null
        }

        // The screen in format v1 (docs/10); `view` knows which stable id each of its lines stands for.
        val turn = ModelPrompt.turn(t.subgoal, t.goal, t.last.takeLast(LAST_ACTIONS), s, engine::tokens)
        val view = turn.view
        val prompt = ModelPrompt.build(turn.user)
        // What the next prompts will share: the system part, and this subgoal's header.
        val stable = listOf(ModelPrompt.FIXED_PREFIX, ModelPrompt.FIXED_PREFIX + turn.user.substring(0, turn.stable))
        val result = engine.run(prompt, ModelPrompt.MAX_TOKENS, stable)
        val decided = nowNs()
        stepsRun++
        synchronized(lock) {
            if (closed || task !== t) return           // a new subgoal or a stop came in meanwhile
            if (result.code == ExecResult.ABORTED || paused) return   // the user took over; the subgoal waits
            t.steps++
            t.modelSteps++
            val parsed: ModelView.Parsed
            val output: String
            if (!result.ok) {
                output = ""
                parsed = giveUp(view, if (result.code == ExecResult.TOO_LONG) "the screen does not fit the model: ${result.text}" else "the model failed: ${result.text}")
            } else {
                output = result.text.trim()
                val p = view.parse(result.text)
                // The same answer on the same unchanged screen, again and again, is a model that is stuck.
                t.sameCount = if (p.error == null && output == t.lastOutput && s.seq == t.lastSeq) t.sameCount + 1 else 0
                t.lastOutput = output
                t.lastSeq = s.seq
                // So is the same answer on a screen it has come back to: open, back, open, back.
                val key = print + "\u0000" + output
                val times = if (p.error == null) t.seen[key] ?: 0 else 0
                if (p.error == null) t.seen[key] = times + 1
                val circle = times >= 1 && (t.lastPrint != print || times >= MAX_SAME)
                parsed = when {
                    t.sameCount >= MAX_SAME -> giveUp(view, "the same step ${MAX_SAME + 1} times with no change on the screen")
                    circle -> giveUp(view, "it is going in circles: the same step again on a screen it was on before")
                    t.modelSteps > MAX_STEPS -> giveUp(view, "no result after $MAX_STEPS steps")
                    else -> p
                }
                if (parsed.error == null) {
                    val pressed = parsed.asWritten.mapNotNull { ((it as? JsonObject)?.get("key") as? JsonPrimitive)?.content }.lastOrNull { it == "back" || it == "home" }
                    if (pressed != null) {
                        t.keyed = pressed
                        t.keyedIn = s.pkg
                    }
                }
            }
            t.lastPrint = print
            dispatch(t, s, parsed, output, result, decided, "model")
        }
    }

    /**
     * A decision made without the model: [actions] on stable ids, or with [why] the end of
     * the step as an `escalate`. Reported like a step of the model, with no tokens.
     */
    private fun byRule(t: Task, s: ScreenState, print: String, actions: JsonArray?, why: String?) {
        val view = ModelView.of(s)
        val wire = actions ?: buildJsonArray { add(buildJsonObject { put("escalate", why.orEmpty().take(MAX_OUT)) }) }
        // For the model's `last`, should it take over: the same actions on the ids it would see.
        val written = wire.map { view.toModelIds(it) ?: it }
        val names = wire.mapNotNull { (it as? JsonObject)?.keys?.firstOrNull() }
        val parsed = ModelView.Parsed(wire, written, names, null)
        val decided = nowNs()
        synchronized(lock) {
            if (closed || task !== t || paused) return
            t.steps++
            t.lastPrint = print
            dispatch(t, s, parsed, JsonObject(mapOf("a" to JsonArray(written))).toString(), ExecResult(ExecResult.OK, ""), decided, "rule")
        }
    }

    // Under the lock: remembers what was decided and sends it as an `act`.
    private fun dispatch(t: Task, s: ScreenState, parsed: ModelView.Parsed, output: String, result: ExecResult, decided: Long, by: String) {
        if (parsed.error == null) t.last.addAll(parsed.asWritten)
        val aid = "x${++aidCounter}"
        val end = parsed.names.lastOrNull { it == "done" || it == "escalate" }.orEmpty()
        val endText = parsed.wire.mapNotNull { ((it as? JsonObject)?.get(end) as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.lastOrNull().orEmpty()
        pending = Pending(t, aid, parsed.wire.size, end.isNotEmpty(), end, endText, s, result, decided, output, by)
        // Anything but waiting and ending is expected to change the screen.
        t.heldPrint = if (afterActMs > 0 && parsed.names.any { it != "done" && it != "escalate" && it != "wait" }) NamedStep.fingerprint(s) else ""
        t.heldAsked = false
        send(
            buildJsonObject {
                put("v", 1)
                put("type", "act")
                put("aid", aid)
                put("seq", s.seq)
                put("actions", parsed.wire)
            }.toString(),
        )
    }

    private fun giveUp(view: ModelView, why: String): ModelView.Parsed = view.parse("""{"a":[{"escalate":${JsonPrimitive(why)}}]}""")

    // The app answers every action of a batch. The first answer has the step's timing; the
    // last one, or the first failure, ends the wait.
    private fun onResult(m: JsonObject) {
        val p = pending ?: return
        if (str(m, "aid") != p.aid) return
        val i = (m["i"] as? JsonPrimitive)?.intOrNull ?: 0
        val ok = bool(m, "ok")
        if (i == 0) reportStep(p, m, ok)
        if (ok && i < p.count - 1) return
        pending = null
        if (p.ends || !ok && fatal(str(m, "err"))) {
            if (task === p.task) {
                task = null
                // What ended it: the model's own `done` or `escalate` (or the loop's, when it gave
                // up for the model), or an answer of the app after which it does not go on.
                if (ok) end(p.task, p.end, p.endText) else end(p.task, "failed", str(m, "err"))
            }
        } else if (task === p.task && !paused) {
            // The screen gets a moment to show what the action did (see [Task.heldPrint]).
            var wait = afterActMs
            if (!ok) {
                // Nothing was done. An element that is gone says more: the screen decided on was
                // an old one (an app that is just starting), and the new one may take a while.
                if (p.by == "rule") p.task.named?.refused()
                if (str(m, "err") == "not_found" && afterActMs > 0) {
                    wait = afterActMs * GONE_WAITS
                    p.task.heldPrint = NamedStep.fingerprint(p.state)
                    p.task.heldAsked = false
                }
            }
            p.task.heldUntilNs = System.nanoTime() + wait * 1_000_000
            askForState()
        }
    }

    /**
     * The subgoal is over, and how: `done` or `escalate` (the model's, or the loop's when it gave
     * up for the model), `failed` (an answer of the app after which the loop does not go on; the
     * answer is the text), `replaced` (a new subgoal came), `cancelled` (`subgoal_cancel`) or
     * `stopped`. A planner waits for this.
     */
    private fun end(t: Task, result: String, text: String) {
        send(
            buildJsonObject {
                put("v", 1)
                put("type", "exec_end")
                put("sg", t.sg)
                put("result", result)
                put("text", text.take(MAX_OUT))
                put("steps", t.steps)
            }.toString(),
        )
    }

    private fun reportStep(p: Pending, m: JsonObject, ok: Boolean) {
        // "State ready → action dispatched" (docs/09 §5): from the state's own ready time to the
        // moment the dispatcher started on the first action. Same clock on both sides.
        val start = long(m, "t_exec_start_ns").takeIf { it > 0 } ?: long(m, "t_recv_ns").takeIf { it > 0 } ?: p.tDecidedNs
        send(
            buildJsonObject {
                put("v", 1)
                put("type", "exec_step")
                put("sg", p.task.sg)
                put("step", p.task.steps)
                put("seq", p.state.seq)
                put("aid", p.aid)
                put("prompt_tokens", p.result.promptTokens)
                put("cached_tokens", p.result.cachedTokens)
                put("generated_tokens", p.result.generatedTokens)
                put("prefill_ms", ms(p.result.prefillUs * 1000))
                put("generate_ms", ms(p.result.generateUs * 1000))
                put("total_ms", ms(start - p.state.tReadyNs))
                put("t_ready_ns", p.state.tReadyNs)
                put("t_decided_ns", p.tDecidedNs)
                put("t_dispatch_ns", start)
                put("ok", ok)
                put("by", p.by)
                put("out", p.output.take(MAX_OUT))
            }.toString(),
        )
    }

    private fun ms(ns: Long): Double = Math.round(ns / 10_000.0) / 100.0

    private fun str(o: JsonObject, key: String): String = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""

    private fun bool(o: JsonObject, key: String): Boolean = (o[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private fun long(o: JsonObject, key: String): Long = (o[key] as? JsonPrimitive)?.longOrNull ?: 0L

    companion object {
        /** docs/02 §2.2: the executor sees its last three actions. */
        const val LAST_ACTIONS = 3

        /**
         * Decisions of the model for one step. A step is "a named thing on this screen or one
         * screen away" (docs/13), so a dozen is already a step that went wrong; it was 30.
         */
        const val MAX_STEPS = 12
        const val MAX_SAME = 2
        const val MAX_OUT = 200

        /** The rules start over on a new screen this often in one step, and give up on the second page without the name. */
        const val MAX_RULE_TURNS = 4
        const val MAX_NOT_HERE = 2

        /**
         * How long after an action's answer its screen may still be on the way. The same
         * 1.2 s `tools/device_test.py` waits, for the same reason.
         */
        const val AFTER_ACT_MS = 1200L

        /** After `not_found` the screen that was decided on is kept back this many times as long. */
        const val GONE_WAITS = 3

        /** A screen with nothing on it is looked at again this often, this far apart. */
        const val MAX_EMPTY_WAITS = 10
        const val EMPTY_WAIT_MS = 300L

        /**
         * Answers after which trying the next screen makes no sense: the agent was stopped, the
         * action was malformed, or the user or the safety gate said no (asking again at once
         * would only put the same question to them again).
         */
        fun fatal(err: String): Boolean = err == "stopped" || err == "bad_action" || err == "cancelled_by_user" || err.startsWith("blocked")
    }
}
