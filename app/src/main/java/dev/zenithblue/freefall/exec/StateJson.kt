package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/** Reads a `state` message back into a [ScreenState]: the inverse of `Protocol.state`. */
object StateJson {
    fun parse(m: JsonObject): ScreenState? {
        val nodes = (m["nodes"] as? JsonArray ?: return null).map { node(it as? JsonObject ?: return null) ?: return null }
        return ScreenState(
            seq = long(m, "seq") ?: return null,
            pkg = str(m, "pkg"),
            act = str(m, "act"),
            ime = bool(m, "ime"),
            rot = (m["rot"] as? JsonPrimitive)?.intOrNull ?: 0,
            stable = bool(m, "stable"),
            loading = bool(m, "loading"),
            trunc = bool(m, "trunc"),
            tEventNs = long(m, "t_event_ns") ?: 0L,
            tReadyNs = long(m, "t_ready_ns") ?: 0L,
            nodes = nodes,
        )
    }

    private fun node(o: JsonObject): UiNode? {
        val b = o["b"] as? JsonArray ?: return null
        if (b.size != 4) return null
        val box = b.map { (it as? JsonPrimitive)?.intOrNull ?: return null }
        val id = str(o, "id")
        if (id.isEmpty()) return null
        return UiNode(
            id = id,
            role = str(o, "r"),
            text = str(o, "t"),
            desc = str(o, "d"),
            rid = str(o, "rid"),
            x1 = box[0],
            y1 = box[1],
            x2 = box[2],
            y2 = box[3],
            flags = str(o, "f"),
            window = (o["w"] as? JsonPrimitive)?.intOrNull ?: -1,
        )
    }

    private fun str(o: JsonObject, key: String): String = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""

    private fun bool(o: JsonObject, key: String): Boolean = (o[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private fun long(o: JsonObject, key: String): Long? = (o[key] as? JsonPrimitive)?.longOrNull
}
