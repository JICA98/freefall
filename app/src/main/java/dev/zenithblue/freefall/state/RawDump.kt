package dev.zenithblue.freefall.state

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
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The accessibility tree before [ScreenStateBuilder] has touched it, as JSON and back.
 *
 * Debug builds answer the `dump_raw` message with it, so a screen seen on a device can become
 * a unit test: the dump is saved under `app/src/test/resources/dumps/` and the test builds a
 * state from it on the JVM. Password text is never written.
 *
 * Node: `{"c":class,"rid":…,"t":text,"d":desc,"b":[l,t,r,b],"f":flags,"p":pkg,"k":[children]}`
 * with empty fields left out. Flags: c clickable, l long-clickable, e editable, k checkable,
 * K checked, s scrollable, f focusable, F focused, x disabled, p password, i invisible,
 * g spinner, w WebView.
 */
object RawDump {
    fun toJson(built: BuiltState): JsonObject = buildJsonObject {
        put("pkg", built.state.pkg)
        put("act", built.state.act)
        put("w", built.screenW)
        put("h", built.screenH)
        put("rot", built.state.rot)
        put("ime", built.state.ime)
        putJsonArray("windows") {
            for (w in built.windows) add(
                buildJsonObject {
                    put("pkg", w.pkg)
                    put("type", w.type)
                    put("focused", w.focused)
                    put("root", node(w.root))
                }
            )
        }
    }

    fun toSnapshot(json: String): Snapshot {
        val o = Json.parseToJsonElement(json) as JsonObject
        val windows = (o["windows"] as JsonArray).map { el ->
            val w = el as JsonObject
            RawWindow(
                root = rawNode(w["root"] as JsonObject),
                pkg = str(w["pkg"]).orEmpty(),
                type = int(w["type"]) ?: RawWindow.TYPE_APPLICATION,
                focused = (w["focused"] as? JsonPrimitive)?.booleanOrNull ?: false,
            )
        }
        return Snapshot(
            windows = windows,
            pkg = str(o["pkg"]).orEmpty(),
            activity = str(o["act"]).orEmpty(),
            screenW = int(o["w"]) ?: 0,
            screenH = int(o["h"]) ?: 0,
            rotation = int(o["rot"]) ?: 0,
            imeVisible = (o["ime"] as? JsonPrimitive)?.booleanOrNull ?: false,
        )
    }

    private fun node(n: RawNode): JsonObject = buildJsonObject {
        putIfSet("c", n.className)
        putIfSet("rid", n.rid)
        if (!n.password) putIfSet("t", n.text)
        putIfSet("d", n.desc)
        put("b", buildJsonArray { add(n.left); add(n.top); add(n.right); add(n.bottom) })
        val flags = buildString {
            if (n.clickable) append('c')
            if (n.longClickable) append('l')
            if (n.editable) append('e')
            if (n.checkable) append('k')
            if (n.checked) append('K')
            if (n.scrollable) append('s')
            if (n.focusable) append('f')
            if (n.focused) append('F')
            if (!n.enabled) append('x')
            if (n.password) append('p')
            if (!n.visible) append('i')
            if (n.indeterminateProgress) append('g')
            if (n.webView) append('w')
        }
        if (flags.isNotEmpty()) put("f", flags)
        putIfSet("p", n.pkg)
        if (n.children.isNotEmpty()) putJsonArray("k") { for (c in n.children) add(node(c)) }
    }

    private fun rawNode(o: JsonObject): RawNode {
        val b = o["b"] as JsonArray
        val f = str(o["f"]).orEmpty()
        val n = RawNode(
            className = str(o["c"]),
            rid = str(o["rid"]),
            text = str(o["t"]),
            desc = str(o["d"]),
            left = int(b[0]) ?: 0, top = int(b[1]) ?: 0, right = int(b[2]) ?: 0, bottom = int(b[3]) ?: 0,
            clickable = 'c' in f, longClickable = 'l' in f, editable = 'e' in f, checkable = 'k' in f, checked = 'K' in f,
            scrollable = 's' in f, focusable = 'f' in f, focused = 'F' in f, enabled = 'x' !in f, password = 'p' in f,
            visible = 'i' !in f, indeterminateProgress = 'g' in f, webView = 'w' in f,
            pkg = str(o["p"]),
        )
        (o["k"] as? JsonArray)?.forEach { n.add(rawNode(it as JsonObject)) }
        return n
    }

    private fun JsonObjectBuilder.putIfSet(key: String, value: String?) {
        if (!value.isNullOrEmpty()) put(key, value)
    }

    private fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun int(e: JsonElement?): Int? = (e as? JsonPrimitive)?.intOrNull
}
