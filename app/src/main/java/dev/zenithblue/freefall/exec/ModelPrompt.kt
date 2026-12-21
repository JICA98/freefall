package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.state.ScreenState
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The exact prompt the executor was trained on (docs/10, format v1): the Qwen chat template
 * with thinking switched off, the fixed system text, and as the user turn one JSON header line
 * followed by one line per element ([PromptV1]). Any change here, a space included, moves the
 * model away from what it was trained on.
 */
object ModelPrompt {
    const val MAX_TOKENS = 48
    const val TEMPERATURE = 0f

    /** The system text of format v1, the same string as `SYSTEM_V1` in `tools/executor_v1/to_v1.py`. */
    const val SYSTEM_V1: String =
        "You are Freefall's executor. Given a subgoal and the current Android screen, one element per line: " +
            "id role \"text\" d=\"desc\" #resource-id flags @x,y (centre, % of screen); flags: c=clickable l=long e=editable " +
            "k=checkable K=checked s=scrollable F=focused x=disabled p=password. Reply with ONLY compact JSON " +
            "{\"a\":[actions]}. Actions: {\"tap\":\"eN\"} {\"tap\":{\"x\":..,\"y\":..}} {\"long_press\":\"eN\"} " +
            "{\"type\":{\"id\":\"eN\",\"text\":\"..\"}} {\"scroll\":{\"dir\":\"up|down|left|right\"}} {\"key\":\"back|home|enter\"} " +
            "{\"open_app\":\"App Name\"} {\"wait\":{\"until\":\"stable\"}} {\"done\":\"..\"} {\"escalate\":\"..\"}"

    /**
     * The user turn for one screen, and the view that maps the model's ids back.
     *
     * @param last the previous actions of this task, oldest first, as the model wrote them
     * @param count tokens of a text for the model that reads the prompt ([ExecEngine.tokens]);
     *   the screen's lines are kept under [PromptV1.MAX_TOKENS] with it
     */
    fun turn(subgoal: String, goal: String, last: List<JsonElement>, state: ScreenState, count: (String) -> Int): PromptV1.Turn =
        PromptV1.render(subgoal, goal, last, ModelView.of(state), count)

    /** The whole prompt. The model's answer starts right after the last character. */
    fun build(user: String): String =
        FIXED_PREFIX + user + "<|im_end|>\n" + "<|im_start|>assistant\n<think>\n\n</think>\n\n"

    /** The part of the prompt that never changes; the model's cache keeps it from step to step. */
    const val FIXED_PREFIX: String = "<|im_start|>system\n" + SYSTEM_V1 + "<|im_end|>\n<|im_start|>user\n"

    /**
     * `{"subgoal":…,"goal":…,"last":[…],"screen":{…}}`: the retired v0 user turn (docs/09 §2).
     * Not sent to the model any more. It is the input `tools/executor_v1/to_v1.py` converts,
     * so a dump in this form is what the golden tests of the v1 format start from.
     */
    fun dump(subgoal: String, goal: String, last: List<JsonElement>, view: ModelView): JsonObject = buildJsonObject {
        put("subgoal", subgoal)
        put("goal", goal)
        putJsonArray("last") { for (a in last) add(a) }
        put("screen", view.screen())
    }
}
