package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal

/**
 * The executor's screen format v1, "compact lines" (docs/10): one JSON header line, then one
 * line per element.
 *
 * This is a port of `tools/executor_v1/to_v1.py`, the converter the model's training data was
 * made with, and it has to give the same bytes: every choice below that looks arbitrary (what
 * is counted, in which order things are dropped, how a number is rounded) is that file's.
 * `tools/tests/golden_v1` holds outputs of that file; `PromptV1GoldenTest` compares with them.
 *
 * Where docs/10 and to_v1.py differ, this follows to_v1.py and says so (also DEVIATIONS).
 *
 * The budget counts tokens (docs/11 note 2, docs/12): the element lines may take [MAX_TOKENS]
 * tokens of the model's own tokenizer. Characters were a poor stand-in: a line's fixed part
 * (id, role, flags, position) is a dozen tokens for some twenty characters, so real screens
 * came to 2 to 2.8 characters a token, not 4. The steps that make a screen fit are unchanged.
 *
 * Plain Kotlin, unit tested.
 */
object PromptV1 {
    /** The limit for the element lines, in tokens, each line counted with its newline. */
    const val MAX_TOKENS = 900

    private const val TEXT = 60
    private const val TEXT_SHORT = 40
    private const val DESC = 40
    private const val RID = 24

    /** One user turn: its text and the screen as the model sees it in that text. */
    class Turn(
        /** The header line and the element lines, joined by "\n", no newline at the end. */
        val user: String,
        /** The elements of [user] in order, with the ids `e1…eN` the model sees. Maps them back to stable ids. */
        val view: ModelView,
        val trunc: Boolean,
        /**
         * How many characters at the start of [user] stay the same for the whole subgoal: the
         * header up to where the previous actions begin. The engine uses it as a place to come
         * back to (models with a running state cannot go back to an arbitrary place).
         */
        val stable: Int,
    ) {
        val n: Int get() = view.n
    }

    /**
     * @param view the screen in the model's first numbering (`ModelView.of`); what to_v1.py reads as `screen`
     * @param last the previous actions of this task as the model wrote them
     * @param count the number of tokens of a text for the model that will read the prompt. It
     *   is asked for one element line at a time, with the line's newline at the end, and the
     *   lines' counts are added up. (For this tokenizer the sum is the count of the joined
     *   lines; the rule is the sum either way.) Each distinct line is asked for once.
     * @param limit the most tokens the element lines may take
     */
    fun render(
        subgoal: String,
        goal: String,
        last: List<JsonElement>,
        view: ModelView,
        count: (String) -> Int,
        limit: Int = MAX_TOKENS,
    ): Turn {
        // to_v1.py sorts again; the sort is stable, so a view that is already in order stays as it is.
        var nodes = view.nodes.sortedWith(compareBy<UiNode>({ it.y1 }, { it.x1 }))
        val main = mainWindow(nodes)
        var trunc = view.trunc
        var textLimit = TEXT
        var keepDesc = true

        // The size is taken with the ids the screen came with, before the lines are renumbered
        // (as to_v1.py does); a renumbered id is never longer, so the final lines fit too.
        val counted = HashMap<String, Int>()
        fun cost(n: UiNode, tl: Int, kd: Boolean): Int = line(n, n.id, tl, kd, main).let { l -> counted.getOrPut(l) { count(l + "\n") } }
        fun size(list: List<UiNode>, tl: Int, kd: Boolean): Int = list.sumOf { cost(it, tl, kd) }

        if (size(nodes, TEXT, true) > limit) {
            trunc = true
            // 1. Elements nobody can act on go first, the ones farthest from anything interactive first.
            val centres = nodes.filter { interactive(it) }.map { intArrayOf(it.x1 + it.x2, it.y1 + it.y2) }
            fun far(n: UiNode): Int {
                // Twice the Manhattan distance between centres: the same order, and no halves.
                val x = n.x1 + n.x2
                val y = n.y1 + n.y2
                return centres.minOfOrNull { Math.abs(x - it[0]) + Math.abs(y - it[1]) } ?: 0
            }
            val drop = ArrayDeque(nodes.filter { !interactive(it) }.sortedByDescending { far(it) })
            val kept = nodes.toMutableList()
            var total = size(kept, TEXT, true)
            while (drop.isNotEmpty() && total > limit) {
                val d = drop.removeFirst()
                val at = kept.indexOfFirst { it === d }
                kept.removeAt(at)
                total -= cost(d, TEXT, true)
            }
            nodes = kept
            // 2. and 3. to_v1.py does not look at the full-length text again once the screen was
            // over the limit: the text is cut to 40 from here on, also when step 1 was enough.
            textLimit = TEXT_SHORT
            if (size(nodes, TEXT_SHORT, true) > limit) keepDesc = false
            // 4. Last resort: from the bottom of the list.
            var left = size(nodes, textLimit, keepDesc)
            while (nodes.isNotEmpty() && left > limit) {
                left -= cost(nodes.last(), textLimit, keepDesc)
                nodes = nodes.dropLast(1)
            }
        }

        val shown = view.narrowed(nodes.map { it.id })
        val out = StringBuilder()
        out.append("{\"subgoal\":").append(quote(subgoal))
            .append(",\"goal\":").append(quote(goal))
            .append(",\"last\":[")
        val stable = out.length
        last.forEachIndexed { i, a ->
            if (i > 0) out.append(',')
            dump(a, out)
        }
        out.append("],\"pkg\":").append(quote(view.pkg))
            .append(",\"n\":").append(nodes.size)
            .append(",\"trunc\":").append(if (trunc) "true" else "false").append('}')
        nodes.forEachIndexed { i, n -> out.append('\n').append(line(n, "e${i + 1}", textLimit, keepDesc, main)) }
        return Turn(out.toString(), shown, trunc, stable)
    }

    /** `c`, `l`, `e` or `s`: something can be done with the element. */
    private fun interactive(n: UiNode): Boolean = n.flags.any { it == 'c' || it == 'l' || it == 'e' || it == 's' }

    private fun window(n: UiNode): Int = if (n.window >= 0) n.window else 0

    /**
     * The window most elements belong to. to_v1.py takes `max(set(ws), key=ws.count)`; with two
     * windows equally full that is the first one Python's set hands out, which for the small
     * numbers window indexes are is the lowest index.
     */
    private fun mainWindow(nodes: List<UiNode>): Int {
        val counts = HashMap<Int, Int>()
        for (n in nodes) counts.merge(window(n), 1, Int::plus)
        var best = 0
        var bestCount = -1
        for (w in counts.keys.sorted()) {
            val c = counts.getValue(w)
            if (c > bestCount) {
                best = w
                bestCount = c
            }
        }
        return best
    }

    /** One element line: `id role "text" d="desc" #rid flags @x,y w=K`, optional fields left out. */
    internal fun line(n: UiNode, id: String, textLimit: Int, keepDesc: Boolean, main: Int): String {
        val sb = StringBuilder(96)
        sb.append(id).append(' ').append(n.role)
        if (n.text.isNotEmpty()) sb.append(' ').append(quote(first(n.text, textLimit)))
        if (keepDesc && n.desc.isNotEmpty() && n.desc != n.text) sb.append(" d=").append(quote(first(n.desc, DESC)))
        if (n.rid.isNotEmpty()) sb.append(" #").append(first(n.rid, RID))
        if (n.flags.isNotEmpty()) sb.append(' ').append(n.flags)
        sb.append(" @").append(percent(n.x1 + n.x2)).append(',').append(percent(n.y1 + n.y2))
        val w = window(n)
        if (w != main) sb.append(" w=").append(w)
        return sb.toString()
    }

    /**
     * The centre in percent from the sum of two 0..1000 edges: `round(sum / 20)`, half to even
     * as Python's `round` does it. `Math.rint` is half to even; `Math.round` is not.
     */
    internal fun percent(sum: Int): Int = Math.rint(sum / 20.0).toInt()

    /** Python's `s[:n]`: the first n code points. */
    internal fun first(s: String, n: Int): String =
        if (s.length <= n || s.codePointCount(0, s.length) <= n) s else s.substring(0, s.offsetByCodePoints(0, n))

    /** Python's `json.dumps(s, ensure_ascii=False)` for a string. */
    internal fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000c' -> sb.append("\\f")
                else -> if (ch < ' ') sb.append("\\u").append(String.format("%04x", ch.code)) else sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }

    /** Python's `json.dumps(x, ensure_ascii=False, separators=(',', ':'))` for what the model wrote. */
    internal fun dump(e: JsonElement, out: StringBuilder) {
        when (e) {
            is JsonNull -> out.append("null")
            is JsonPrimitive -> if (e.isString) out.append(quote(e.content)) else out.append(number(e.content))
            is JsonArray -> {
                out.append('[')
                e.forEachIndexed { i, v ->
                    if (i > 0) out.append(',')
                    dump(v, out)
                }
                out.append(']')
            }
            is JsonObject -> {
                out.append('{')
                var firstKey = true
                for ((k, v) in e) {
                    if (!firstKey) out.append(',')
                    firstKey = false
                    out.append(quote(k)).append(':')
                    dump(v, out)
                }
                out.append('}')
            }
        }
    }

    /**
     * A JSON literal that is not a string, as Python writes it after reading it: `true`, `false`,
     * whole numbers as they are, and other numbers as Python's `repr` of the float.
     */
    internal fun number(literal: String): String {
        if (literal == "true" || literal == "false") return literal
        if (literal.matches(Regex("-?\\d+"))) return if (literal.trimStart('-').all { it == '0' }) "0" else literal
        val d = literal.toDoubleOrNull() ?: return literal
        if (d.isNaN() || d.isInfinite()) return literal
        if (d == 0.0) return if (1.0 / d < 0) "-0.0" else "0.0"
        // The shortest digits that give the number back, then Python's rule for where the point goes.
        val bd = BigDecimal(java.lang.Double.toString(Math.abs(d))).stripTrailingZeros()
        val digits = bd.unscaledValue().toString()
        val point = digits.length - bd.scale() // digits before the decimal point
        val sign = if (d < 0) "-" else ""
        val body = if (point > -4 && point <= 16) {
            when {
                point <= 0 -> "0." + "0".repeat(-point) + digits
                point >= digits.length -> digits + "0".repeat(point - digits.length) + ".0"
                else -> digits.substring(0, point) + "." + digits.substring(point)
            }
        } else {
            val exp = point - 1
            val mantissa = if (digits.length == 1) digits else digits[0] + "." + digits.substring(1)
            mantissa + "e" + (if (exp < 0) "-" else "+") + Math.abs(exp).toString().padStart(2, '0')
        }
        return sign + body
    }
}
