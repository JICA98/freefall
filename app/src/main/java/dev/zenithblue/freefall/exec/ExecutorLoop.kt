package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.state.ScreenState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
 * Two threads use it: the socket's reader calls [onMessage], and the model's thread sits in
 * [runSteps]. Plain Kotlin; the model is behind [ExecEngine], so tests run it with a fake.
 */
class ExecutorLoop(
    private val engine: ExecEngine,
    private val send: (String) -> Unit,
    private val nowNs: () -> Long,
) {
    private class Task(val sg: String, val subgoal: String, val goal: String) {
        val last = ArrayList<JsonElement>()
        var steps = 0
        var sameCount = 0
        var lastOutput = ""
        var lastSeq = -1L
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
                    task = Task(str(m, "sg").ifEmpty { "sg" }, subgoal, str(m, "goal").trim().ifEmpty { subgoal })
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
                while (!closed && !ready()) lock.wait()
                if (closed) return
                t = task!!
                s = state!!
                fresh = false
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

    private fun askForState() {
        if (asked) return
        asked = true
        send("""{"v":1,"type":"get_state"}""")
    }

    private fun step(t: Task, s: ScreenState) {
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
                parsed = when {
                    t.sameCount >= MAX_SAME -> giveUp(view, "the same step ${MAX_SAME + 1} times with no change on the screen")
                    t.steps > MAX_STEPS -> giveUp(view, "no result after $MAX_STEPS steps")
                    else -> p
                }
            }
            if (parsed.error == null) t.last.addAll(parsed.asWritten)
            val aid = "x${++aidCounter}"
            val end = parsed.names.lastOrNull { it == "done" || it == "escalate" }.orEmpty()
            val endText = parsed.wire.mapNotNull { ((it as? JsonObject)?.get(end) as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }.lastOrNull().orEmpty()
            pending = Pending(t, aid, parsed.wire.size, end.isNotEmpty(), end, endText, s, result, decided, output)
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
        const val MAX_STEPS = 30
        const val MAX_SAME = 2
        const val MAX_OUT = 200

        /**
         * Answers after which trying the next screen makes no sense: the agent was stopped, the
         * action was malformed, or the user or the safety gate said no (asking again at once
         * would only put the same question to them again).
         */
        fun fatal(err: String): Boolean = err == "stopped" || err == "bad_action" || err == "cancelled_by_user" || err.startsWith("blocked")
    }
}
