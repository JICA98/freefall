package dev.zenithblue.freefall.net

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.ActionParser
import dev.zenithblue.freefall.act.BadActionException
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
    data class Say(val text: String) : Inbound()
    data class Confirm(val aid: String, val i: Int, val ok: Boolean) : Inbound()
    object Resume : Inbound()
    object Stop : Inbound()
    /** [debounceMs] is null when the controller did not ask for one (the app's setting is used). */
    data class BenchStart(val variant: String, val n: Int, val mode: String, val debounceMs: Int? = null) : Inbound()
    data class Invalid(val reason: String) : Inbound()
}

/** Wire format v1 (docs/04-protocol.md): compact JSON, one message per WebSocket frame. */
object Protocol {
    const val V = 1
    const val DEFAULT_FRAME_SIDE = 672

    // ---- app -> controller -------------------------------------------------------------

    fun hello(device: String, app: String, w: Int, h: Int, token: String): String = msg("hello") {
        put("device", device)
        put("app", app)
        put("w", w)
        put("h", h)
        put("token", token)
    }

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
            "say" -> Inbound.Say((string(obj["text"]) ?: return Inbound.Invalid("say needs text")).take(200))
            "confirm" -> {
                val aid = string(obj["aid"]) ?: return Inbound.Invalid("confirm needs aid")
                val ok = (obj["ok"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                    ?: return Inbound.Invalid("confirm needs ok")
                Inbound.Confirm(aid, int(obj["i"]) ?: 0, ok)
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
            else -> Inbound.Invalid("unknown type ${type?.take(24)}")
        }
    }

    private fun string(el: JsonElement?): String? = (el as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun int(el: JsonElement?): Int? = (el as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
}
