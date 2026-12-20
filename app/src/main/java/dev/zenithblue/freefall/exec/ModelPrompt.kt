package dev.zenithblue.freefall.exec

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The exact prompt the executor was trained on (docs/09 §2): the Qwen chat template with
 * thinking switched off, and one compact JSON object as the user turn. Any change here, a
 * space included, moves the model away from what it was trained on.
 */
object ModelPrompt {
    const val MAX_TOKENS = 48
    const val TEMPERATURE = 0f

    /**
     * `{"subgoal":…,"goal":…,"last":[…],"screen":{…}}` as compact JSON. The part that stays
     * the same from step to step comes first, so the model's cache can reuse it.
     *
     * @param last the previous actions of this task, oldest first, as the model wrote them
     */
    fun user(subgoal: String, goal: String, last: List<JsonElement>, view: ModelView): String =
        userObject(subgoal, goal, last, view).toString()

    fun userObject(subgoal: String, goal: String, last: List<JsonElement>, view: ModelView): JsonObject = buildJsonObject {
        put("subgoal", subgoal)
        put("goal", goal)
        putJsonArray("last") { for (a in last) add(a) }
        put("screen", view.screen())
    }

    /** The whole prompt. The model's answer starts right after the last character. */
    fun build(system: String, user: String): String =
        "<|im_start|>system\n" + system + "<|im_end|>\n" +
            "<|im_start|>user\n" + user + "<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"

    /** The part of the prompt that does not change while the system text stays the same. */
    fun fixedPrefix(system: String): String = "<|im_start|>system\n" + system + "<|im_end|>\n<|im_start|>user\n"
}
