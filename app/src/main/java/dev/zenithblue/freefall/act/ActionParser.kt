package dev.zenithblue.freefall.act

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Strict parser for the action grammar of docs/04-protocol.md
 * (JSON Schema: assets/action.schema.json). Exactly one key per action object, no unknown
 * fields, values range checked. Anything else is a [BadActionException] ("bad_action").
 */
object ActionParser {
    const val MAX_BATCH = 8
    const val MAX_WAIT_MS = 5000
    const val MAX_SWIPE_MS = 5000
    const val MAX_TEXT = 4000
    const val MAX_APP_NAME = 80

    private val idRe = Regex("e[1-9][0-9]{0,8}")
    private val pkgRe = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

    fun isId(s: String): Boolean = idRe.matches(s)

    @Throws(BadActionException::class)
    fun parseBatch(el: JsonElement?): List<Action> {
        val arr = el as? JsonArray ?: bad("actions must be an array")
        if (arr.isEmpty()) bad("actions is empty")
        if (arr.size > MAX_BATCH) bad("more than $MAX_BATCH actions")
        return arr.map { parse(it) }
    }

    @Throws(BadActionException::class)
    fun parse(el: JsonElement): Action {
        val obj = el as? JsonObject ?: bad("action must be an object")
        if (obj.size != 1) bad("action must have exactly one key")
        val (key, value) = obj.entries.first()
        return when (key) {
            "tap" -> Action.Tap(target(value, "tap"))
            "long_press" -> Action.LongPress(target(value, "long_press"))
            "type" -> {
                val o = fields(value, "type", setOf("id", "text", "submit"))
                val text = str(o["text"], "type.text")
                if (text.length > MAX_TEXT) bad("type.text too long")
                val id = o["id"]?.let { id(it, "type.id") }
                val submit = o["submit"]?.let { bool(it, "type.submit") } ?: false
                Action.Type(id, text, submit)
            }
            "scroll" -> {
                val o = fields(value, "scroll", setOf("id", "dir"))
                val dir = when (str(o["dir"], "scroll.dir")) {
                    "up" -> Dir.UP
                    "down" -> Dir.DOWN
                    "left" -> Dir.LEFT
                    "right" -> Dir.RIGHT
                    else -> bad("scroll.dir must be up, down, left or right")
                }
                Action.Scroll(o["id"]?.let { id(it, "scroll.id") }, dir)
            }
            "swipe" -> {
                val o = fields(value, "swipe", setOf("x1", "y1", "x2", "y2", "ms"))
                val ms = o["ms"]?.let { int(it, "swipe.ms", 1, MAX_SWIPE_MS) } ?: 250
                Action.Swipe(
                    coord(o["x1"], "swipe.x1"), coord(o["y1"], "swipe.y1"),
                    coord(o["x2"], "swipe.x2"), coord(o["y2"], "swipe.y2"), ms,
                )
            }
            "key" -> {
                val name = str(value, "key")
                Action.Key(KeyName.values().firstOrNull { it.wire == name } ?: bad("unknown key"))
            }
            "open_app" -> {
                val app = str(value, "open_app")
                if (app.length > 255) bad("open_app is too long")
                if (pkgRe.matches(app)) {
                    Action.OpenApp(app)
                } else {
                    // Not a package name: an app name such as "Gmail", looked up when it runs.
                    val name = app.trim()
                    if (name.isEmpty() || name.length > MAX_APP_NAME) bad("open_app must be a package name or an app name")
                    if (name.any { it.isISOControl() }) bad("open_app has a control character")
                    Action.OpenApp("", name)
                }
            }
            "open_url" -> {
                val url = str(value, "open_url")
                val lower = url.lowercase()
                if (!(lower.startsWith("http://") || lower.startsWith("https://")) || url.length > 2048 ||
                    url.any { it.isWhitespace() }
                ) bad("open_url must be http or https")
                Action.OpenUrl(url)
            }
            "wait" -> {
                val o = value as? JsonObject ?: bad("wait must be an object")
                if (o.size != 1) bad("wait takes ms or until")
                when (o.keys.first()) {
                    "ms" -> Action.WaitMs(int(o["ms"], "wait.ms", 0, MAX_WAIT_MS))
                    "until" -> if (str(o["until"], "wait.until") == "stable") Action.WaitStable
                    else bad("wait.until must be stable")
                    else -> bad("wait takes ms or until")
                }
            }
            "done" -> Action.Done(str(value, "done"))
            "escalate" -> Action.Escalate(str(value, "escalate"))
            else -> bad("unknown action")
        }
    }

    private fun target(el: JsonElement, what: String): Target = when (el) {
        is JsonPrimitive -> Target.Id(id(el, what))
        is JsonObject -> {
            val o = fields(el, what, setOf("x", "y"))
            Target.Point(coord(o["x"], "$what.x"), coord(o["y"], "$what.y"))
        }
        else -> bad("$what must be an id or a point")
    }

    private fun fields(el: JsonElement, what: String, allowed: Set<String>): JsonObject {
        val o = el as? JsonObject ?: bad("$what must be an object")
        for (k in o.keys) if (k !in allowed) bad("$what has an unknown field")
        return o
    }

    private fun str(el: JsonElement?, what: String): String {
        val p = el as? JsonPrimitive ?: bad("$what must be a string")
        if (!p.isString) bad("$what must be a string")
        return p.content
    }

    private fun id(el: JsonElement, what: String): String {
        val s = str(el, what)
        if (!isId(s)) bad("$what must be an element id like e14")
        return s
    }

    private fun int(el: JsonElement?, what: String, min: Int, max: Int): Int {
        val p = el as? JsonPrimitive ?: bad("$what must be a number")
        if (p.isString) bad("$what must be a number")
        val v = p.intOrNull ?: bad("$what must be a whole number")
        if (v < min || v > max) bad("$what must be $min..$max")
        return v
    }

    private fun coord(el: JsonElement?, what: String): Int = int(el, what, 0, 1000)

    private fun bool(el: JsonElement, what: String): Boolean {
        val p = el as? JsonPrimitive ?: bad("$what must be true or false")
        if (p.isString) bad("$what must be true or false")
        return p.booleanOrNull ?: bad("$what must be true or false")
    }

    private fun bad(message: String): Nothing = throw BadActionException(message)
}
