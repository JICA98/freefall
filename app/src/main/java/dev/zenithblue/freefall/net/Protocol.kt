package dev.zenithblue.freefall.net

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.ActionParser
import dev.zenithblue.freefall.act.BadActionException
import dev.zenithblue.freefall.overlay.DrawItem
import dev.zenithblue.freefall.overlay.DrawKind
import dev.zenithblue.freefall.overlay.Drawings
import dev.zenithblue.freefall.overlay.Pt
import dev.zenithblue.freefall.safety.AskCoordinator
import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.StateDiff
import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/** A message from the controller (or a local executor), already validated. */
sealed class Inbound {
    data class Act(val aid: String, val seq: Long?, val actions: List<Action>) : Inbound()

    /** An `act` whose action list did not parse. Answered with one `bad_action` result. */
    data class BadAct(val aid: String, val reason: String) : Inbound()
    object GetState : Inbound()

    /** Debug builds only: the accessibility tree behind the latest state (see RawDump). */
    object DumpRaw : Inbound()
    data class GetFrame(val req: String, val maxSide: Int) : Inbound()
    data class Highlight(val id: String, val ms: Int) : Inbound()
    /** [stream] = append to the reply on the bar; otherwise replace it (docs/08 §2). */
    data class Say(val text: String, val stream: Boolean = false) : Inbound()

    /** The current step in plain words, for the bar's status line. */
    data class Status(val text: String) : Inbound()
    data class Draw(val items: List<DrawItem>) : Inbound()

    /** [dids] = null clears every drawing. */
    data class Clear(val dids: List<String>?) : Inbound()
    data class Notice(val text: String, val ms: Int) : Inbound()
    data class Confirm(val aid: String, val i: Int, val ok: Boolean) : Inbound()

    /** A question from the planner to the user: a sheet with Allow and Cancel for [ms]. */
    data class Ask(val qid: String, val text: String, val ms: Int) : Inbound()
    object Resume : Inbound()
    object Stop : Inbound()
    /** [debounceMs] is null when the controller did not ask for one (the app's setting is used). */
    data class BenchStart(val variant: String, val n: Int, val mode: String, val debounceMs: Int? = null) : Inbound()
    /** Work for the on-device executor (docs/09 §3): passed on to it as it came. */
    /** [mode] is "auto" (a named step is tried without the model first) or "model" (the model only). */
    data class Subgoal(val sg: String, val subgoal: String, val goal: String, val mode: String = "auto") : Inbound()

    /** The controller takes a subgoal back; an empty [sg] means whichever is in work. */
    data class SubgoalCancel(val sg: String) : Inbound()

    /** The on-device executor reports one step it decided. [json] is the message as it came. */
    data class ExecStep(
        val sg: String,
        val step: Int,
        val promptTokens: Int,
        val cachedTokens: Int,
        val generatedTokens: Int,
        val prefillMs: Double,
        val generateMs: Double,
        val totalMs: Double,
        val tReadyNs: Long,
        val tDecidedNs: Long,
        val tDispatchNs: Long,
        val ok: Boolean,
        val json: String,
        /** Who decided the step: "model", or "rule" for a named step carried out without it. */
        val by: String = "model",
    ) : Inbound()

    /** The on-device executor says that a subgoal is over, and how (docs/04). */
    data class ExecEnd(val sg: String, val result: String, val text: String, val steps: Int) : Inbound()

    /** The on-device executor says how it is doing: loading, ready, unavailable. */
    data class ExecStatus(val state: String, val detail: String, val model: String, val json: String) : Inbound()
    data class Invalid(val reason: String) : Inbound()
}

/** Wire format v1 (docs/04-protocol.md): compact JSON, one message per WebSocket frame. */
object Protocol {
    const val V = 1
    const val DEFAULT_FRAME_SIDE = 672
    const val MAX_SAY = 600
    const val MAX_SUBGOAL = 500
    const val MAX_EXEC_TEXT = 200
    val EXEC_ENDS = setOf("done", "escalate", "failed", "replaced", "cancelled", "stopped")
    const val DEFAULT_NOTICE_MS = 20_000

    // ---- app -> controller -------------------------------------------------------------

    fun hello(device: String, app: String, w: Int, h: Int, token: String, instructions: String = "", executor: Boolean = false): String = msg("hello") {
        put("device", device)
        put("app", app)
        put("w", w)
        put("h", h)
        put("token", token)
        // The user's custom instructions (docs/08 §8), left out when there are none.
        if (instructions.isNotEmpty()) put("instructions", instructions)
        // An on-device executor runs with this session (docs/09 §3): `subgoal` has someone to go to.
        if (executor) put("executor", true)
    }

    /** The executor's `exec_end`, as the app passes it on to the controller. */
    fun execEnd(sg: String, result: String, text: String, steps: Int): String = msg("exec_end") {
        put("sg", sg)
        put("result", result)
        put("text", text)
        put("steps", steps)
    }

    // ---- the command bar and the drawings (docs/08 §6) ----------------------------------

    /** What the user typed into the bar. */
    fun userText(text: String, tNs: Long): String = msg("user_text") {
        put("text", text)
        put("t_ns", tNs)
    }

    /** The microphone was switched on (`start`) or off (`end`). The audio itself is not sent yet. */
    fun userVoice(state: String, tNs: Long): String = msg("user_voice") {
        put("state", state)
        put("t_ns", tNs)
    }

    fun drawClosed(did: String, by: String): String = msg("draw_closed") {
        put("did", did)
        put("by", by)
    }

    fun drawGone(did: String, why: String): String = msg("draw_gone") {
        put("did", did)
        put("why", why)
    }

    fun resetMemory(): String = msg("reset_memory") {}

    /** Answer to `dump_raw` in debug builds. */
    fun raw(seq: Long, dump: JsonObject): String = msg("raw") {
        put("seq", seq)
        put("dump", dump)
    }

    fun node(n: UiNode): JsonObject = buildJsonObject {
        put("id", n.id)
        put("r", n.role)
        if (n.text.isNotEmpty()) put("t", n.text)
        if (n.desc.isNotEmpty()) put("d", n.desc)
        if (n.rid.isNotEmpty()) put("rid", n.rid)
        put("b", bounds(n))
        if (n.flags.isNotEmpty()) put("f", n.flags)
        if (n.window >= 0) put("w", n.window)
    }

    /** Only the fields that differ. A field that became empty is sent as "". */
    fun changed(old: UiNode, new: UiNode): JsonObject = buildJsonObject {
        put("id", new.id)
        if (old.role != new.role) put("r", new.role)
        if (old.text != new.text) put("t", new.text)
        if (old.desc != new.desc) put("d", new.desc)
        if (old.rid != new.rid) put("rid", new.rid)
        if (old.x1 != new.x1 || old.y1 != new.y1 || old.x2 != new.x2 || old.y2 != new.y2) put("b", bounds(new))
        if (old.flags != new.flags) put("f", new.flags)
        if (old.window != new.window && new.window >= 0) put("w", new.window)
    }

    fun state(s: ScreenState): String = msg("state") {
        put("seq", s.seq)
        put("pkg", s.pkg)
        put("act", s.act)
        put("ime", s.ime)
        put("rot", s.rot)
        put("stable", s.stable)
        put("loading", s.loading)
        put("n", s.n)
        put("trunc", s.trunc)
        put("t_event_ns", s.tEventNs)
        put("t_ready_ns", s.tReadyNs)
        putJsonArray("nodes") { for (n in s.nodes) add(node(n)) }
    }

    fun diff(cur: ScreenState, base: Long, d: StateDiff): String = msg("diff") {
        put("seq", cur.seq)
        put("base", base)
        put("stable", cur.stable)
        put("loading", cur.loading)
        put("t_event_ns", cur.tEventNs)
        put("t_ready_ns", cur.tReadyNs)
        if (d.add.isNotEmpty()) putJsonArray("add") { for (n in d.add) add(node(n)) }
        if (d.chg.isNotEmpty()) putJsonArray("chg") { for ((o, n) in d.chg) add(changed(o, n)) }
        if (d.rm.isNotEmpty()) putJsonArray("rm") { for (id in d.rm) add(id) }
    }

    fun actionResult(
        aid: String,
        i: Int,
        err: String?,
        tRecvNs: Long,
        tExecStartNs: Long,
        tExecEndNs: Long,
        tNextStableNs: Long?,
        stateSeq: Long,
        /** Name and package of the apps an `open_app` by name could mean; only sent with that error. */
        candidates: List<Pair<String, String>>? = null,
    ): String = msg("action_result") {
        put("aid", aid)
        put("i", i)
        put("ok", err == null)
        put("err", err)
        put("t_recv_ns", tRecvNs)
        put("t_exec_start_ns", tExecStartNs)
        put("t_exec_end_ns", tExecEndNs)
        put("t_next_stable_ns", tNextStableNs)
        put("state_seq", stateSeq)
        if (candidates != null) {
            putJsonArray("candidates") {
                for ((name, pkg) in candidates) add(buildJsonObject { put("name", name); put("pkg", pkg) })
            }
        }
    }

    fun paused(by: String, tNs: Long): String = msg("paused") {
        put("by", by)
        put("t_ns", tNs)
    }

    fun resumed(tNs: Long): String = msg("resumed") { put("t_ns", tNs) }

    fun stopped(by: String): String = msg("stopped") { put("by", by) }

    /** The user's answer to `ask`. [by] is user, timeout or busy; only the user can say yes. */
    fun answer(qid: String, ok: Boolean, by: String): String = msg("answer") {
        put("qid", qid)
        put("ok", ok)
        put("by", by)
    }

    fun confirmNeeded(aid: String, i: Int, reason: String, target: String?, text: String): String =
        msg("confirm_needed") {
            put("aid", aid)
            put("i", i)
            put("reason", reason)
            if (target != null) put("target", target)
            put("text", text)
        }

    fun frame(req: String, jpegB64: String, w: Int, h: Int, tCaptureNs: Long): String = msg("frame") {
        put("req", req)
        put("jpeg_b64", jpegB64)
        put("w", w)
        put("h", h)
        put("t_capture_ns", tCaptureNs)
    }

    /** Not in docs/04: a `frame` that could not be captured. See docs/DEVIATIONS.md. */
    fun frameError(req: String, err: String): String = msg("frame") {
        put("req", req)
        put("err", err)
    }

    fun bench(
        run: String,
        variant: String,
        trial: Int,
        tVisibleNs: Long,
        tEventNs: Long,
        tReadyNs: Long,
        tRecvNs: Long,
        tExecEndNs: Long,
        tClickedNs: Long,
        ok: Boolean,
    ): String = msg("bench") {
        put("run", run)
        put("variant", variant)
        put("trial", trial)
        put("t_visible_ns", tVisibleNs)
        put("t_event_ns", tEventNs)
        put("t_ready_ns", tReadyNs)
        put("t_recv_ns", tRecvNs)
        put("t_exec_end_ns", tExecEndNs)
        put("t_clicked_ns", tClickedNs)
        put("ok", ok)
    }

    /** Not in docs/04: tells the controller a message was not understood. */
    fun error(reason: String): String = msg("error") { put("reason", reason) }

    private fun bounds(n: UiNode): JsonArray = buildJsonArray {
        add(n.x1)
        add(n.y1)
        add(n.x2)
        add(n.y2)
    }

    private inline fun msg(type: String, body: JsonObjectBuilder.() -> Unit): String =
        buildJsonObject {
            put("v", V)
            put("type", type)
            body()
        }.toString()

    // ---- controller -> app -------------------------------------------------------------

    fun parseInbound(text: String): Inbound {
        val parsed: JsonObject? = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            null
        }
        val obj = parsed ?: return Inbound.Invalid("not a JSON object")
        val v = (obj["v"] as? JsonPrimitive)?.intOrNull
        if (v != V) return Inbound.Invalid("unsupported v")
        return when (val type = string(obj["type"])) {
            "act" -> {
                val aid = string(obj["aid"]) ?: return Inbound.Invalid("act needs aid")
                if (aid.isEmpty() || aid.length > 64) return Inbound.Invalid("bad aid")
                val seq = (obj["seq"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                try {
                    Inbound.Act(aid, seq, ActionParser.parseBatch(obj["actions"]))
                } catch (e: BadActionException) {
                    Inbound.BadAct(aid, e.message ?: "bad action")
                }
            }
            "get_state" -> Inbound.GetState
            "dump_raw" -> Inbound.DumpRaw
            "get_frame" -> {
                val req = string(obj["req"]) ?: return Inbound.Invalid("get_frame needs req")
                val side = int(obj["max_side"]) ?: DEFAULT_FRAME_SIDE
                Inbound.GetFrame(req.take(64), side.coerceIn(64, 2048))
            }
            "highlight" -> {
                val id = string(obj["id"]) ?: return Inbound.Invalid("highlight needs id")
                if (!ActionParser.isId(id)) return Inbound.Invalid("highlight needs an element id")
                Inbound.Highlight(id, (int(obj["ms"]) ?: 800).coerceIn(50, 5000))
            }
            "say" -> {
                val text = string(obj["text"]) ?: return Inbound.Invalid("say needs text")
                val stream = (obj["stream"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: false
                Inbound.Say(text.take(MAX_SAY), stream)
            }
            "status" -> Inbound.Status((string(obj["text"]) ?: return Inbound.Invalid("status needs text")).take(200))
            "notice" -> {
                val text = string(obj["text"]) ?: return Inbound.Invalid("notice needs text")
                Inbound.Notice(text.take(200), (int(obj["ms"]) ?: DEFAULT_NOTICE_MS).coerceIn(1000, 60_000))
            }
            "draw" -> {
                val items = obj["items"] as? JsonArray ?: return Inbound.Invalid("draw needs items")
                if (items.isEmpty() || items.size > Drawings.MAX_ITEMS) return Inbound.Invalid("draw takes 1 to ${Drawings.MAX_ITEMS} items")
                try {
                    Inbound.Draw(items.map { drawItem(it) })
                } catch (e: BadActionException) {
                    Inbound.Invalid("draw: ${e.message}")
                }
            }
            "clear" -> {
                val dids = obj["dids"] ?: return Inbound.Clear(null)
                val list = (dids as? JsonArray)?.map { string(it) ?: return Inbound.Invalid("clear.dids must be strings") }
                    ?: return Inbound.Invalid("clear.dids must be an array")
                Inbound.Clear(list)
            }
            "confirm" -> {
                val aid = string(obj["aid"]) ?: return Inbound.Invalid("confirm needs aid")
                val ok = (obj["ok"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                    ?: return Inbound.Invalid("confirm needs ok")
                Inbound.Confirm(aid, int(obj["i"]) ?: 0, ok)
            }
            "ask" -> {
                val qid = string(obj["qid"]) ?: return Inbound.Invalid("ask needs qid")
                if (qid.isEmpty() || qid.length > 64) return Inbound.Invalid("bad qid")
                val text = string(obj["text"])?.trim().orEmpty()
                if (text.isEmpty()) return Inbound.Invalid("ask needs text")
                val ms = (int(obj["ms"]) ?: AskCoordinator.DEFAULT_MS).coerceIn(AskCoordinator.MIN_MS, AskCoordinator.MAX_MS)
                Inbound.Ask(qid, text.take(AskCoordinator.MAX_TEXT), ms)
            }
            "resume" -> Inbound.Resume
            "stop" -> Inbound.Stop
            "bench_start" -> {
                val variant = string(obj["variant"]) ?: "native"
                val mode = string(obj["mode"]) ?: "remote"
                if (variant != "native" && variant != "webview") return Inbound.Invalid("unknown variant")
                if (mode != "remote" && mode != "local") return Inbound.Invalid("unknown mode")
                // debounce_ms is not in docs/04 (see docs/DEVIATIONS.md): runs B1 and B2 differ only in it.
                val debounce = int(obj["debounce_ms"])?.coerceIn(30, 300)
                Inbound.BenchStart(variant, (int(obj["n"]) ?: 30).coerceIn(1, 500), mode, debounce)
            }
            "subgoal" -> {
                val subgoal = string(obj["subgoal"])?.trim().orEmpty()
                if (subgoal.isEmpty()) return Inbound.Invalid("subgoal needs subgoal")
                Inbound.Subgoal(
                    sg = (string(obj["sg"]) ?: "").take(64),
                    subgoal = subgoal.take(MAX_SUBGOAL),
                    goal = (string(obj["goal"])?.trim().orEmpty()).take(MAX_SUBGOAL),
                    mode = if (string(obj["mode"]) == "model") "model" else "auto",
                )
            }
            "subgoal_cancel" -> Inbound.SubgoalCancel((string(obj["sg"]) ?: "").take(64))
            "exec_step" -> Inbound.ExecStep(
                sg = (string(obj["sg"]) ?: "").take(64),
                step = int(obj["step"]) ?: 0,
                promptTokens = int(obj["prompt_tokens"]) ?: 0,
                cachedTokens = int(obj["cached_tokens"]) ?: 0,
                generatedTokens = int(obj["generated_tokens"]) ?: 0,
                prefillMs = double(obj["prefill_ms"]),
                generateMs = double(obj["generate_ms"]),
                totalMs = double(obj["total_ms"]),
                tReadyNs = long(obj["t_ready_ns"]),
                tDecidedNs = long(obj["t_decided_ns"]),
                tDispatchNs = long(obj["t_dispatch_ns"]),
                ok = (obj["ok"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: false,
                json = text,
                by = if (string(obj["by"]) == "rule") "rule" else "model",
            )
            "exec_end" -> {
                val result = string(obj["result"]) ?: return Inbound.Invalid("exec_end needs result")
                if (result !in EXEC_ENDS) return Inbound.Invalid("exec_end: unknown result")
                Inbound.ExecEnd(
                    sg = (string(obj["sg"]) ?: "").take(64),
                    result = result,
                    text = (string(obj["text"]) ?: "").take(MAX_EXEC_TEXT),
                    steps = (int(obj["steps"]) ?: 0).coerceIn(0, 1000),
                )
            }
            "exec_status" -> Inbound.ExecStatus(
                state = (string(obj["state"]) ?: return Inbound.Invalid("exec_status needs state")).take(24),
                detail = (string(obj["detail"]) ?: "").take(300),
                model = (string(obj["model"]) ?: "").take(200),
                json = text,
            )
            else -> Inbound.Invalid("unknown type ${type?.take(24)}")
        }
    }

    /** A subgoal as the app passes it to the on-device executor. */
    fun subgoal(sg: String, subgoal: String, goal: String, mode: String = "auto"): String = msg("subgoal") {
        put("sg", sg)
        put("subgoal", subgoal)
        put("goal", goal.ifEmpty { subgoal })
        if (mode == "model") put("mode", mode)
    }

    /** A cancelled subgoal as the app passes it to the on-device executor. */
    fun subgoalCancel(sg: String): String = msg("subgoal_cancel") {
        put("sg", sg)
    }

    private fun double(el: JsonElement?): Double = (el as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toDoubleOrNull() ?: 0.0

    private fun long(el: JsonElement?): Long = (el as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: 0L

    private val didRe = Regex("[A-Za-z0-9_.-]{1,32}")

    @Throws(BadActionException::class)
    private fun drawItem(el: JsonElement): DrawItem {
        fun bad(why: String): Nothing = throw BadActionException(why)
        val o = el as? JsonObject ?: bad("an item must be an object")
        val did = string(o["did"]) ?: bad("an item needs did")
        if (!didRe.matches(did)) bad("did must be 1 to 32 letters, digits, _ . or -")
        val kindName = string(o["kind"]) ?: bad("$did needs kind")
        val kind = DrawKind.values().firstOrNull { it.wire == kindName } ?: bad("$did has an unknown kind")
        fun point(key: String): Pt? {
            val p = o[key] ?: return null
            val po = p as? JsonObject ?: bad("$did.$key must be {x,y}")
            val x = int(po["x"]) ?: bad("$did.$key needs x")
            val y = int(po["y"]) ?: bad("$did.$key needs y")
            if (x !in 0..1000 || y !in 0..1000) bad("$did.$key is outside 0–1000")
            return Pt(x, y)
        }
        val target = o["target"]?.let { t ->
            val id = string(t) ?: bad("$did.target must be an element id")
            if (!ActionParser.isId(id)) bad("$did.target must be an element id")
            id
        }
        val at = point("at")
        val from = point("from")
        // "label" on a circle and "text" on a note are the same thing to the app.
        val text = (string(o["text"]) ?: string(o["label"]) ?: "").take(Drawings.MAX_TEXT)
        val pts = (o["pts"] as? JsonArray)?.map { p ->
            val pair = p as? JsonArray ?: bad("$did.pts must be [[x,y],…]")
            val x = int(pair.getOrNull(0)) ?: bad("$did.pts must be [[x,y],…]")
            val y = int(pair.getOrNull(1)) ?: bad("$did.pts must be [[x,y],…]")
            if (pair.size != 2 || x !in 0..1000 || y !in 0..1000) bad("$did.pts is outside 0–1000")
            Pt(x, y)
        } ?: emptyList()
        when (kind) {
            DrawKind.CIRCLE, DrawKind.POINTER -> if (target == null && at == null) bad("$did needs target or at")
            DrawKind.ARROW -> if (target == null && at == null) bad("$did needs target or at")
            DrawKind.NOTE -> {
                if (target == null && at == null) bad("$did needs at or target")
                if (text.isBlank()) bad("$did needs text")
            }
            DrawKind.PATH -> if (pts.size < 2 || pts.size > Drawings.MAX_POINTS) bad("$did.pts takes 2 to ${Drawings.MAX_POINTS} points")
        }
        val closed = (o["closed"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: false
        val ms = (int(o["ms"]) ?: 0).coerceIn(0, Drawings.MAX_MS)
        return DrawItem(did, kind, target, at, from, text, pts, closed, ms)
    }

    private fun string(el: JsonElement?): String? = (el as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun int(el: JsonElement?): Int? = (el as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
}
