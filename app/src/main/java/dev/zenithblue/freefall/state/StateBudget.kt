package dev.zenithblue.freefall.state

/**
 * Keeps a screen inside the size the on-device model can read in time (docs/09 §1): a hard
 * cap of [MAX_TOKENS] tokens for the screen as the model gets it, at about [CHARS_PER_TOKEN]
 * characters of this JSON per token. Plain Kotlin, unit tested.
 *
 * When a screen is over the cap, in this order:
 *  1. drop plain text nodes, the ones farthest from anything that can be acted on first;
 *  2. cut every `t` to [SHORT_TEXT] characters ([Texts.cut]: never half an emoji);
 *  3. cut every `d` the same way, then drop `d` where the node has a `t`;
 *  4. drop what else cannot be acted on (images, the keyboard marker);
 *  5. drop the smallest elements that can be acted on.
 * Steps 4 and 5 are not in the brief; they are what makes the cap a hard one.
 */
object StateBudget {
    const val MAX_TOKENS = 900
    const val CHARS_PER_TOKEN = 4
    const val SHORT_TEXT = 40

    class Item(val node: UiNode, val area: Long, val order: Int)

    class Fitted(val nodes: List<UiNode>, val cut: Boolean)

    fun tokens(chars: Int): Int = (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN

    /** Tokens of the screen as the model gets it: `{"pkg":…,"n":…,"trunc":…,"nodes":[…]}`. */
    fun screenTokens(pkg: String, nodes: List<UiNode>): Int = tokens(screenChars(pkg, nodes))

    fun screenChars(pkg: String, nodes: List<UiNode>): Int {
        // {"pkg":…,"n":…,"trunc":false,"nodes":[…]} with the longer of true and false
        var chars = 38 + jsonString(pkg) + digits(nodes.size)
        for (n in nodes) chars += nodeChars(n) + 1
        if (nodes.isNotEmpty()) chars -= 1
        return chars
    }

    /** Length of the node as compact JSON, as `Protocol.node` writes it. */
    fun nodeChars(n: UiNode): Int {
        var chars = 2 + 5 + jsonString(n.id) + 1 + 4 + jsonString(n.role)
        if (n.text.isNotEmpty()) chars += 1 + 4 + jsonString(n.text)
        if (n.desc.isNotEmpty()) chars += 1 + 4 + jsonString(n.desc)
        if (n.rid.isNotEmpty()) chars += 1 + 6 + jsonString(n.rid)
        chars += 1 + 4 + 5 + digits(n.x1) + digits(n.y1) + digits(n.x2) + digits(n.y2)
        if (n.flags.isNotEmpty()) chars += 1 + 4 + jsonString(n.flags)
        if (n.window >= 0) chars += 1 + 4 + digits(n.window)
        return chars
    }

    fun interactive(n: UiNode): Boolean = n.flags.any { it == 'c' || it == 'l' || it == 'e' || it == 'k' || it == 's' }

    fun fit(pkg: String, items: List<Item>, maxTokens: Int = MAX_TOKENS): Fitted {
        val limit = maxTokens * CHARS_PER_TOKEN
        var nodes = items.map { it.node }
        if (screenChars(pkg, nodes) <= limit) return Fitted(nodes, false)

        val live = items.toMutableList()
        fun size() = screenChars(pkg, live.map { it.node })
        val targets = items.filter { interactive(it.node) }.map { it.node }

        /** Drops from [candidates], farthest from an interactive node first, until the screen fits. */
        fun dropFar(candidates: List<Item>) {
            val ordered = candidates.sortedWith(
                compareByDescending<Item> { distance(it.node, targets) }.thenByDescending { it.order }
            )
            var chars = size()
            for (item in ordered) {
                if (chars <= limit) return
                live.remove(item)
                chars -= nodeChars(item.node) + 1
            }
        }

        fun rewrite(change: (UiNode) -> UiNode) {
            for (i in live.indices) {
                val old = live[i]
                val new = change(old.node)
                if (new !== old.node) live[i] = Item(new, old.area, old.order)
            }
        }

        dropFar(live.filter { it.node.role == "txt" && !interactive(it.node) })
        if (size() > limit) rewrite { if (it.text.length > SHORT_TEXT) it.copy(text = Texts.cut(it.text, SHORT_TEXT).trimEnd()) else it }
        if (size() > limit) rewrite { if (it.desc.length > SHORT_TEXT) it.copy(desc = Texts.cut(it.desc, SHORT_TEXT).trimEnd()) else it }
        if (size() > limit) rewrite { if (it.desc.isNotEmpty() && it.text.isNotEmpty()) it.copy(desc = "") else it }
        if (size() > limit) dropFar(live.filter { !interactive(it.node) })
        if (size() > limit) {
            val smallestFirst = live.sortedWith(compareBy<Item> { it.area }.thenByDescending { it.order })
            var chars = size()
            for (item in smallestFirst) {
                if (chars <= limit) break
                live.remove(item)
                chars -= nodeChars(item.node) + 1
            }
        }
        nodes = live.sortedBy { it.order }.map { it.node }
        return Fitted(nodes, true)
    }

    /** Gap between a node and the nearest of [targets] in screen units; 0 when they touch or overlap. */
    private fun distance(n: UiNode, targets: List<UiNode>): Long {
        if (targets.isEmpty()) return n.y1.toLong()  // nothing to act on: keep the top of the screen
        var best = Long.MAX_VALUE
        for (t in targets) {
            val dx = maxOf(0, maxOf(t.x1 - n.x2, n.x1 - t.x2)).toLong()
            val dy = maxOf(0, maxOf(t.y1 - n.y2, n.y1 - t.y2)).toLong()
            val d = dx * dx + dy * dy
            if (d < best) best = d
        }
        return best
    }

    /** Length of [s] as a JSON string with its quotes. */
    private fun jsonString(s: String): Int {
        var chars = s.length + 2
        for (ch in s) {
            when {
                ch == '"' || ch == '\\' || ch == '\n' || ch == '\r' || ch == '\t' || ch == '\b' || ch == '\u000C' -> chars += 1
                ch < ' ' -> chars += 5
            }
        }
        return chars
    }

    private fun digits(v: Int): Int = when {
        v < 0 -> 1 + digits(-v)
        v < 10 -> 1
        v < 100 -> 2
        v < 1000 -> 3
        v < 10000 -> 4
        else -> v.toString().length
    }
}
