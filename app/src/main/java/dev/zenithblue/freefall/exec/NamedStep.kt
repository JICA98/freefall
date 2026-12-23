package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A step that names the thing it is about, carried out without the model (DEVIATIONS item 92).
 *
 * A planner's steps are mostly of three kinds: "Open Display", "Turn on Dark theme", "Scroll
 * down to About phone". For those the screen's own words say what to do: find the element with
 * that name, scroll the list when it is not there, tap it, and say what came of it. Plain code
 * does that the same way every time; the model is asked only when this cannot tell.
 *
 * It is careful on purpose. It acts only on a name that fits one element, it never guesses
 * between two, and whatever it does not understand it leaves to the model ([Decision.Pass]).
 * One object looks at one stretch of screens; after the model has had its turn the loop
 * starts a new one on the next screen that is new ([visited]).
 * What it sends are ordinary actions: the safety gate and the touch arbiter see them like any
 * other.
 *
 * Plain Kotlin, unit tested ([parse], [find]) and tested through the loop.
 */
class NamedStep private constructor(
    val kind: Kind,
    /** The names to look for, most exact first ("display settings", then "display"). */
    val names: List<String>,
    /** For [Kind.SET]: on or off. */
    val on: Boolean,
    /** The thing's name as the step wrote it, for messages. */
    val shown: String,
) {
    enum class Kind { TAP, SET, FIND }

    /** What to do on one screen. */
    sealed class Decision {
        /** Send these actions (stable ids) and look at the next screen. */
        class Act(val actions: JsonArray) : Decision()

        /** The step is finished. */
        object Done : Decision()

        /** The step cannot be finished, and why; the planner is told. */
        class GiveUp(val why: String) : Decision()

        /**
         * The list was looked through to both ends and the name is not on this page. It may be
         * on another one: where to go from here is the model's to say, once; after that this
         * is the end of the step, with [why].
         */
        class NotHere(val why: String) : Decision()

        /** Not for this code: the model decides, from here on. */
        object Pass : Decision()
    }

    private enum class Phase { SEEK, TAPPED }

    private var phase = Phase.SEEK
    private var down = true
    private var scrolls = 0
    private var before = ""        // the screen before the last scroll or tap
    private var tappedId = ""
    private var refusals = 0
    private var seekPkg = ""       // the app whose list is being scrolled

    /** How many screens this has decided on. */
    var decisions = 0
        private set

    /** The screens this has looked at, by their prints: where it need not be asked again. */
    val visited = HashSet<String>()

    /**
     * The app did not carry out what was decided last (the element was gone: the screen was no
     * longer the one decided on). Nothing was tapped or scrolled, so the next screen is looked
     * at as if nothing had been decided; the second time the model takes over.
     */
    fun refused() {
        refusals++
        phase = Phase.SEEK
        before = ""
    }

    fun next(s: ScreenState): Decision {
        decisions++
        val print = fingerprint(s)
        visited.add(print)
        if (refusals >= MAX_REFUSED) return Decision.Pass
        if (phase == Phase.TAPPED) return afterTap(s, print)
        // On the home screen a name is an app's, and opening apps is `open_app`: the model's.
        if (homeApp(s.pkg)) return Decision.Pass
        when (val hit = find(s)) {
            is Found.One -> return onTarget(hit.node, print)
            Found.Unsure -> return Decision.Pass
            Found.None -> Unit
        }
        // Not on the screen. A list may have it further down, or further up.
        if (!hasList(s)) return Decision.Pass
        // The scrolling ended up in another app: not what was meant.
        if (scrolls > 0 && s.pkg != seekPkg) return Decision.Pass
        seekPkg = s.pkg
        if (scrolls > 0 && print == before) {
            // The last scroll moved nothing: this end of the list is reached.
            if (!down) return Decision.NotHere("“$shown” is not on this screen: the list was scrolled to both ends")
            down = false
        }
        if (scrolls >= MAX_SCROLLS) return Decision.NotHere("“$shown” did not come up in $MAX_SCROLLS scrolls")
        scrolls++
        before = print
        return Decision.Act(buildJsonArray { add(buildJsonObject { put("scroll", buildJsonObject { put("dir", if (down) "down" else "up") }) }) })
    }

    private fun onTarget(node: UiNode, print: String): Decision {
        if (kind == Kind.FIND) return Decision.Done
        if ('x' in node.flags) return Decision.GiveUp("“$shown” is greyed out")
        if (kind == Kind.SET) {
            if ('k' !in node.flags && 'K' !in node.flags) return Decision.Pass
            if (('K' in node.flags) == on) return Decision.Done      // already as wanted
        }
        phase = Phase.TAPPED
        before = print
        tappedId = node.id
        return Decision.Act(buildJsonArray { add(buildJsonObject { put("tap", node.id) }) })
    }

    private fun afterTap(s: ScreenState, print: String): Decision {
        if (kind == Kind.SET) {
            val node = s.nodes.firstOrNull { it.id == tappedId }
            return when {
                node != null && ('K' in node.flags) == on -> Decision.Done
                node != null && print == before -> Decision.GiveUp("“$shown” is still ${if (on) "off" else "on"} after a tap")
                // Something came up instead (a question, another page): the model reads it.
                else -> Decision.Pass
            }
        }
        // A tap on a named thing has done its work when the screen is another one.
        return if (print != before) Decision.Done else Decision.Pass
    }

    private sealed class Found {
        class One(val node: UiNode) : Found()
        object Unsure : Found()
        object None : Found()
    }

    private fun find(s: ScreenState): Found {
        for (name in names) {
            val found = find(s.nodes, name, kind)
            if (found.size == 1) return Found.One(found[0])
            if (found.size > 1) return Found.Unsure
        }
        // The words are on the screen, but not as the one name of something that takes a tap
        // (part of a longer name, or plain text): not enough to act on, too much to scroll away from.
        return if (names.any { n -> s.nodes.any { node -> labels(node).any { containsWords(it, n) } } }) Found.Unsure else Found.None
    }

    companion object {
        /** A list is given up on after this many scrolls, both directions together. */
        const val MAX_SCROLLS = 16
        const val MAX_NAME = 60

        private val TAP = Regex("^(?:open|tap on|tap|click on|click|press|select|choose|go to|go into)\\s+(.+)$")
        private val SET_FIRST = Regex("^(?:turn|switch|toggle)\\s+(on|off)\\s+(.+)$")
        private val SET_LAST = Regex("^(?:turn|switch|toggle)\\s+(.+)\\s+(on|off)$")
        private val ENABLE = Regex("^(enable|disable)\\s+(.+)$")
        private val FIND = Regex("^(?:scroll(?:\\s+(?:down|up))?\\s+(?:to find|to see|to|until you see)|find|look for)\\s+(.+)$")

        /** Words after a name that say what kind of thing it is, not what it is called. */
        private val KIND_WORDS = setOf(
            "option", "button", "row", "item", "entry", "menu", "tab", "setting", "settings", "page", "screen",
            "section", "link", "icon", "result", "toggle", "switch", "checkbox",
        )

        /** Names that are not an element's: apps (the model's `open_app`), and steps of more than one part. */
        private val NOT_A_NAME = Regex(
            "\\b(?:app|application|then)\\b|[;:\\n]|(?:\\band\\b|,)\\s+(?:then\\s+)?(?:open|tap|click|press|select|choose|go|turn|switch|toggle|enable|disable|scroll|find|type|enter|set|check|wait|swipe|search|look)\\b",
        )

        /** Keys and places that are not on the screen as an element. */
        private val KEYS = setOf(
            "back", "home", "enter", "recents", "back button", "home button", "home screen", "previous screen", "previous page",
            "last screen", "main screen", "notifications", "quick settings",
        )

        /**
         * The step when it is one this code carries out, else null (the model's).
         * Understood: "Open X", "Tap X", "Select X", "Go to X"; "Turn on X", "Turn X off",
         * "Enable X", "Disable X"; "Scroll down to X", "Find X".
         */
        fun parse(subgoal: String): NamedStep? {
            val text = subgoal.trim().trimEnd('.', '!').trim()
            if (text.isEmpty() || text.length > 120) return null
            val low = text.lowercase()
            val kind: Kind
            var on = false
            val rest: String
            val set1 = SET_FIRST.find(low)
            val set2 = SET_LAST.find(low)
            val enable = ENABLE.find(low)
            val find = FIND.find(low)
            val tap = TAP.find(low)
            when {
                set1 != null -> { kind = Kind.SET; on = set1.groupValues[1] == "on"; rest = text.substring(set1.groups[2]!!.range.first) }
                set2 != null -> { kind = Kind.SET; on = set2.groupValues[2] == "on"; rest = text.substring(set2.groups[1]!!.range.first, set2.groups[1]!!.range.last + 1) }
                enable != null -> { kind = Kind.SET; on = enable.groupValues[1] == "enable"; rest = text.substring(enable.groups[2]!!.range.first) }
                find != null -> { kind = Kind.FIND; rest = text.substring(find.groups[1]!!.range.first) }
                tap != null -> { kind = Kind.TAP; rest = text.substring(tap.groups[1]!!.range.first) }
                else -> return null
            }
            var shown = rest.trim()
            if (shown.lowercase().startsWith("the ")) shown = shown.substring(4).trim()
            shown = shown.trim('"', '\'', '“', '”', '‘', '’', '`').trim()
            if (shown.isEmpty() || shown.length > MAX_NAME) return null
            if (shown.lowercase() in KEYS || NOT_A_NAME.containsMatchIn(shown.lowercase())) return null
            val full = normal(shown)
            if (full.isEmpty()) return null
            val names = ArrayList<String>(2)
            names.add(full)
            // "Display settings", "the Wi-Fi option": also the name without the kind word.
            val words = full.split(' ')
            if (words.size > 1 && words.last() in KIND_WORDS) names.add(words.dropLast(1).joinToString(" "))
            return NamedStep(kind, names, on, shown)
        }

        /** Lower case, "&" as "and", every dash a hyphen, other signs as spaces, one space between words. */
        fun normal(s: String): String {
            val sb = StringBuilder(s.length)
            for (ch in s.lowercase()) {
                when {
                    ch.isLetterOrDigit() -> sb.append(ch)
                    ch == '&' -> sb.append(" and ")
                    ch == '+' -> sb.append(" plus ")
                    else -> sb.append(' ')
                }
            }
            return sb.toString().trim().replace(Regex("\\s+"), " ")
        }

        /**
         * What an element is called: its text, its description, and for a row that carries a
         * summary or a state ("Display; Dark theme, font size", "Bluetooth, On") the part before it.
         */
        internal fun labels(node: UiNode): List<String> {
            if (node.role == "ime" || 'p' in node.flags) return emptyList()
            val out = ArrayList<String>(4)
            for (raw in listOf(node.text, node.desc)) {
                if (raw.isEmpty()) continue
                normal(raw).let { if (it.isNotEmpty()) out.add(it) }
                for (mark in charArrayOf(';', ',')) {
                    val cut = raw.indexOf(mark)
                    if (cut > 0) normal(raw.substring(0, cut)).let { if (it.isNotEmpty() && it !in out) out.add(it) }
                }
            }
            return out
        }

        private fun containsWords(label: String, name: String): Boolean = " $label ".contains(" $name ")

        /** After this many actions the app did not carry out, the model decides. */
        const val MAX_REFUSED = 2

        internal fun homeApp(pkg: String): Boolean = pkg.contains("launcher") || pkg.endsWith(".home")

        /**
         * Whether the screen has a list worth scrolling through: at least 30 % of the screen
         * high, and not a pager (those turn sideways). Never in the system's own panels, where a
         * swipe opens and closes the notification shade instead of moving a list.
         */
        internal fun hasList(s: ScreenState): Boolean =
            s.pkg != "com.android.systemui" &&
                s.nodes.any { 's' in it.flags && it.role == "list" && it.y2 - it.y1 >= 300 && !it.rid.contains("pager", ignoreCase = true) }

        private fun actionable(node: UiNode): Boolean =
            node.flags.any { it == 'c' || it == 'k' || it == 'K' || it == 'l' || it == 'e' } || node.role in setOf("btn", "sw", "chk", "tab", "edit")

        private fun checkable(node: UiNode): Boolean = 'k' in node.flags || 'K' in node.flags

        /**
         * The elements called exactly [name] (a name that is only the beginning of an
         * element's words is not acted on: "Display" is not "Display size and text"). To act,
         * only things that take a tap count; for a switch step the switch goes before its row,
         * for a tap the row before its switch. More than one element in the answer means the
         * name does not settle it.
         */
        internal fun find(nodes: List<UiNode>, name: String, kind: Kind): List<UiNode> {
            val called = nodes.filter { node -> labels(node).any { it == name } }
            if (called.isEmpty()) return emptyList()
            // For "find", seeing the words is enough.
            var best = if (kind == Kind.FIND) called else called.filter { actionable(it) }
            if (best.size > 1) {
                val switches = best.filter { checkable(it) }
                val others = best.filter { !checkable(it) }
                if (kind == Kind.SET && switches.isNotEmpty()) best = switches
                if (kind == Kind.TAP && others.isNotEmpty()) best = others
            }
            if (kind == Kind.SET && best.size == 1 && !checkable(best[0])) {
                // The row is named, its switch is not: the one switch on the row's line.
                val row = best[0]
                val onRow = nodes.filter { checkable(it) && labels(it).isEmpty() && (it.y1 + it.y2) / 2 in row.y1..row.y2 }
                if (onRow.size == 1) return onRow
            }
            return if (kind == Kind.FIND && best.isNotEmpty()) listOf(best[0]) else best
        }

        /** Two screens with the same print show the same things in the same places. */
        fun fingerprint(s: ScreenState): String {
            val sb = StringBuilder(s.nodes.size * 24)
            sb.append(s.pkg).append('|').append(s.act).append('\n')
            for (n in s.nodes) {
                sb.append(n.role).append('|').append(n.text).append('|').append(n.desc).append('|').append(n.flags)
                    .append('|').append(n.x1).append(',').append(n.y1).append(',').append(n.x2).append(',').append(n.y2).append('\n')
            }
            return sb.toString()
        }
    }
}
