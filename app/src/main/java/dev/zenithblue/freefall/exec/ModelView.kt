package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.ActionParser
import dev.zenithblue.freefall.act.BadActionException
import dev.zenithblue.freefall.net.Protocol
import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * One screen as the executor model sees it (docs/09 §2, docs/10), and the way back.
 *
 * The model was trained on ids that run `e1…eN` in reading order: nodes sorted by the top and
 * then the left of their bounds. The v1 prompt (docs/10, [PromptV1]) starts from this view,
 * drops what does not fit and numbers what is left again ([narrowed]). The protocol's stable ids look the same (`e17`) but mean
 * something else, so every id that goes to the model or comes back from it is translated here.
 * The stable ids stay the only ids on the wire and in the dispatcher.
 *
 * Plain Kotlin, unit tested.
 */
class ModelView private constructor(
    val pkg: String,
    val trunc: Boolean,
    /** The nodes in model order, carrying their model ids. */
    val nodes: List<UiNode>,
    private val toStable: Map<String, String>,
    private val toModel: Map<String, String>,
) {
    val n: Int get() = nodes.size

    fun stableId(modelId: String): String? = toStable[modelId]

    fun modelId(stableId: String): String? = toModel[stableId]

    /**
     * The same screen with only the elements [keep] (ids of this view, in the order wanted),
     * numbered `e1…eK` again. The v1 prompt (docs/10) numbers its lines like this after it
     * has dropped what did not fit; ids of the new view still map to the stable ids.
     */
    fun narrowed(keep: List<String>): ModelView {
        val byId = nodes.associateBy { it.id }
        val kept = ArrayList<UiNode>(keep.size)
        val stable = HashMap<String, String>(keep.size * 2)
        val model = HashMap<String, String>(keep.size * 2)
        keep.forEachIndexed { i, old ->
            val node = byId[old] ?: throw IllegalArgumentException("no element $old in this view")
            val id = "e${i + 1}"
            kept.add(node.copy(id = id))
            val stableId = toStable.getValue(old)
            stable[id] = stableId
            model[stableId] = id
        }
        return ModelView(pkg, trunc, kept, stable, model)
    }

    /**
     * `{"pkg":…,"n":N,"trunc":…,"nodes":[…]}` with the node keys `id r t d rid b f w` only: the
     * screen in the retired v0 format (docs/09 §2). It is no longer sent to the model; it is
     * what `tools/executor_v1/to_v1.py` reads, so the golden tests' inputs are in this form.
     */
    fun screen(): JsonObject = buildJsonObject {
        put("pkg", pkg)
        put("n", n)
        put("trunc", trunc)
        putJsonArray("nodes") { for (node in nodes) add(Protocol.node(node)) }
    }

    /**
     * What the model wrote, as actions on stable ids. Anything that is not exactly
     * `{"a":[actions]}` in the strict action grammar, or that names an id this screen
     * does not have, comes back as one `escalate`.
     */
    fun parseOutput(text: String): List<Action> = try {
        val root = Json.parseToJsonElement(clip(text)) as? JsonObject ?: fail("output is not an object")
        if (root.size != 1 || "a" !in root) fail("output must be {\"a\":[…]}")
        val list = root["a"] as? JsonArray ?: fail("\"a\" must be an array")
        ActionParser.parseBatch(buildJsonArray { for (a in list) add(toStableIds(a)) })
    } catch (e: BadActionException) {
        listOf(Action.Escalate("model output: ${e.message}"))
    } catch (e: SerializationException) {
        listOf(Action.Escalate("model output: not JSON"))
    } catch (e: IllegalArgumentException) {
        listOf(Action.Escalate("model output: not JSON"))
    }

    /** What [parse] makes of the model's answer. */
    class Parsed(
        /** The actions on stable ids, ready for an `act` message. */
        val wire: JsonArray,
        /** The same actions as the model wrote them, for the next prompt's `last`. */
        val asWritten: List<JsonElement>,
        /** The action names, in order. */
        val names: List<String>,
        /** Set when the answer was unusable and [wire] is one `escalate`. */
        val error: String?,
    )

    /** Like [parseOutput], and keeps the JSON: an executor sends actions on, it does not run them. */
    fun parse(text: String): Parsed {
        try {
            val root = Json.parseToJsonElement(clip(text)) as? JsonObject ?: fail("output is not an object")
            if (root.size != 1 || "a" !in root) fail("output must be {\"a\":[…]}")
            val list = root["a"] as? JsonArray ?: fail("\"a\" must be an array")
            val wire = buildJsonArray { for (a in list) add(toStableIds(a)) }
            val actions = ActionParser.parseBatch(wire)
            return Parsed(wire, list.toList(), actions.map { it.name }, null)
        } catch (e: BadActionException) {
            return unusable("model output: ${e.message}")
        } catch (e: SerializationException) {
            return unusable("model output: not JSON")
        } catch (e: IllegalArgumentException) {
            return unusable("model output: not JSON")
        }
    }

    private fun unusable(why: String): Parsed {
        val escalate = buildJsonObject { put("escalate", why) }
        return Parsed(buildJsonArray { add(escalate) }, listOf(escalate), listOf("escalate"), why)
    }

    /** One of the model's actions with its ids turned into stable ids. For `last` use [toModelIds]. */
    fun toStableIds(action: JsonElement): JsonElement = mapIds(action) { id ->
        toStable[id] ?: fail("no element $id on this screen")
    }

    /** An action on stable ids as the model would have written it; null when an id is not on this screen. */
    fun toModelIds(action: JsonElement): JsonElement? = try {
        mapIds(action) { id -> toModel[id] ?: fail("gone") }
    } catch (e: BadActionException) {
        null
    }

    private fun mapIds(action: JsonElement, map: (String) -> String): JsonElement {
        val obj = action as? JsonObject ?: return action
        if (obj.size != 1) return action
        val (key, value) = obj.entries.first()
        return when (key) {
            "tap", "long_press" ->
                if (value is JsonPrimitive && value.isString) buildJsonObject { put(key, map(value.content)) } else action
            "type", "scroll" -> {
                val args = value as? JsonObject ?: return action
                val id = args["id"] as? JsonPrimitive ?: return action
                if (!id.isString) return action
                buildJsonObject {
                    put(key, buildJsonObject { for ((k, v) in args) if (k == "id") put(k, map(id.content)) else put(k, v) })
                }
            }
            else -> action
        }
    }

    companion object {
        const val STOP = "<|im_end|>"

        fun of(state: ScreenState): ModelView {
            val sorted = state.nodes.withIndex()
                .sortedWith(compareBy<IndexedValue<UiNode>>({ it.value.y1 }, { it.value.x1 }, { it.index }))
            val nodes = ArrayList<UiNode>(sorted.size)
            val toStable = HashMap<String, String>(sorted.size * 2)
            val toModel = HashMap<String, String>(sorted.size * 2)
            sorted.forEachIndexed { i, entry ->
                val modelId = "e${i + 1}"
                nodes.add(entry.value.copy(id = modelId))
                toStable[modelId] = entry.value.id
                toModel[entry.value.id] = modelId
            }
            return ModelView(state.pkg, state.trunc, nodes, toStable, toModel)
        }

        /**
         * A view of nodes that already carry model ids, as they stand in a dump of [screen].
         * For tests that start from such a dump; every id maps to itself.
         */
        internal fun ofModelNodes(pkg: String, trunc: Boolean, nodes: List<UiNode>): ModelView {
            val same = nodes.associate { it.id to it.id }
            return ModelView(pkg, trunc, nodes, same, same)
        }

        /** The text up to the stop marker, without the empty think block some builds echo. */
        private fun clip(text: String): String {
            var s = text
            val stop = s.indexOf(STOP)
            if (stop >= 0) s = s.substring(0, stop)
            val think = s.indexOf("</think>")
            if (think >= 0) s = s.substring(think + "</think>".length)
            return s.trim()
        }

        private fun fail(message: String): Nothing = throw BadActionException(message)
    }
}
