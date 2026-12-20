package dev.zenithblue.freefall.state

/** Difference between two states of the same screen, by element id. */
class StateDiff(
    val add: List<UiNode>,
    val rm: List<String>,
    /** Pairs of (previous, current) for elements whose text, flags, bounds, role or desc differ. */
    val chg: List<Pair<UiNode, UiNode>>,
    private val prevCount: Int,
    private val curCount: Int,
) {
    val touched: Int get() = add.size + rm.size + chg.size
    val isEmpty: Boolean get() = touched == 0

    /** More than half of the nodes are touched: a full state is cheaper and safer. */
    val tooLarge: Boolean get() = touched * 2 > maxOf(prevCount, curCount, 1)

    companion object {
        fun compute(prev: ScreenState, cur: ScreenState): StateDiff {
            val before = HashMap<String, UiNode>(prev.nodes.size * 2)
            for (n in prev.nodes) before[n.id] = n
            val add = ArrayList<UiNode>()
            val chg = ArrayList<Pair<UiNode, UiNode>>()
            val seen = HashSet<String>(cur.nodes.size * 2)
            for (n in cur.nodes) {
                seen.add(n.id)
                val old = before[n.id]
                if (old == null) add.add(n) else if (old != n) chg.add(old to n)
            }
            val rm = ArrayList<String>()
            for (n in prev.nodes) if (n.id !in seen) rm.add(n.id)
            return StateDiff(add, rm, chg, prev.n, cur.n)
        }

        /** A diff only makes sense on the same screen with the same window layout. */
        fun needsFull(prev: ScreenState, cur: ScreenState): Boolean =
            prev.pkg != cur.pkg || prev.act != cur.act || prev.rot != cur.rot || prev.ime != cur.ime ||
                prev.trunc != cur.trunc
    }
}
