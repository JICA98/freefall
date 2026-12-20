package dev.zenithblue.freefall.safety

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.KeyName
import dev.zenithblue.freefall.state.RawNode
import dev.zenithblue.freefall.state.ScreenStateBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

sealed class Verdict {
    object Allow : Verdict()
    data class Confirm(val reason: String, val text: String) : Verdict()
    data class Block(val reason: String) : Verdict()
}

/** The word list of res/raw/safety_rules.json. */
class SafetyRules(confirmWords: List<String>) {
    val confirmWords: List<String> =
        confirmWords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()

    // Longest first, so "place order" is reported rather than "order".
    internal val pattern: Regex? = if (this.confirmWords.isEmpty()) null else Regex(
        "(?<![\\p{L}\\p{N}])(" +
            this.confirmWords.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) } +
            ")(?![\\p{L}\\p{N}])",
        RegexOption.IGNORE_CASE,
    )

    companion object {
        val DEFAULT_WORDS = listOf(
            "send", "pay", "buy", "purchase", "order", "place order", "checkout", "delete", "remove",
            "uninstall", "transfer", "post", "publish", "share", "call", "subscribe",
        )

        val DEFAULT = SafetyRules(DEFAULT_WORDS)

        /** Parses `{"confirm":["send", ...]}`. Falls back to the defaults on any error. */
        fun parse(json: String): SafetyRules = try {
            val obj = Json.parseToJsonElement(json) as JsonObject
            val words = (obj["confirm"] as JsonArray).mapNotNull { el ->
                (el as? JsonPrimitive)?.takeIf { it.isString }?.content
            }
            if (words.isEmpty()) DEFAULT else SafetyRules(words)
        } catch (e: Exception) {
            DEFAULT
        }
    }
}

/**
 * Tier-1 safety gate: rules only, runs on every proposed action, well under a millisecond.
 *  - BLOCK: typing into a password field, or acting inside a denylisted package.
 *  - CONFIRM: the tap target, one of its ancestors, or a sibling in the same row carries
 *    one of the risky words (send, pay, delete, ...).
 */
class SafetyGateT1(
    private val rules: SafetyRules = SafetyRules.DEFAULT,
    private val denylist: () -> Set<String> = { emptySet() },
) {
    /**
     * @param target the node the action lands on (for `type` without id and `key enter`:
     *   the focused field), or null when there is none.
     * @param foregroundPkg package of the app on screen.
     */
    fun check(action: Action, target: RawNode?, foregroundPkg: String): Verdict {
        if (!action.touchesDevice) return Verdict.Allow

        val deny = denylist()
        if (deny.isNotEmpty()) {
            if (action is Action.OpenApp && action.pkg in deny) return Verdict.Block("denylist")
            val leaving = action is Action.OpenApp || action is Action.OpenUrl ||
                (action is Action.Key && action.key != KeyName.ENTER)
            if (foregroundPkg in deny && !leaving) return Verdict.Block("denylist")
        }

        if (action is Action.Type && target != null && target.password) return Verdict.Block("password")

        val gated = when (action) {
            is Action.Tap, is Action.LongPress -> true
            is Action.Type -> action.submit
            is Action.Key -> action.key == KeyName.ENTER
            else -> false
        }
        if (!gated || target == null) return Verdict.Allow

        val pattern = rules.pattern ?: return Verdict.Allow
        for (label in contextLabels(target)) {
            val m = pattern.find(label) ?: continue
            return Verdict.Confirm(m.groupValues[1].lowercase(), label)
        }
        return Verdict.Allow
    }

    companion object {
        const val MAX_ANCESTORS = 4

        /** Target first, then its ancestors, then siblings that share its row. */
        fun contextLabels(target: RawNode): List<String> {
            val out = ArrayList<String>(6)
            fun addLabel(s: String) {
                if (s.isNotEmpty()) out.add(s)
            }
            addLabel(ScreenStateBuilder.visibleLabel(target))
            addLabel(ScreenStateBuilder.clean(target.desc, ScreenStateBuilder.SAFETY_TEXT))

            var p = target.parent
            var hops = 0
            while (p != null && hops < MAX_ANCESTORS) {
                addLabel(ScreenStateBuilder.clean(p.ownLabel, ScreenStateBuilder.SAFETY_TEXT))
                p = p.parent
                hops++
            }

            val parent = target.parent
            if (parent != null) {
                for (s in parent.children) {
                    if (s === target || !s.visible) continue
                    if (sameRow(target, s)) addLabel(ScreenStateBuilder.visibleLabel(s))
                }
            }
            return out
        }

        /** Vertical overlap of at least half of the smaller height. */
        internal fun sameRow(a: RawNode, b: RawNode): Boolean {
            val overlap = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            val smaller = minOf(a.height, b.height)
            return smaller > 0 && overlap * 2 >= smaller
        }
    }
}
