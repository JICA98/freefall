package dev.zenithblue.freefall.state

/**
 * Turns a [Snapshot] of the accessibility windows into a compact [ScreenState].
 * Pure Kotlin: no Android types, so it runs in plain JVM tests.
 */
class ScreenStateBuilder(private val ids: StableIdGen = StableIdGen()) {

    private class Kept(
        val raw: RawNode,
        val window: Int,
        var label: String,
        val desc: String,
        val order: Int,
    )

    fun build(snap: Snapshot, seq: Long, stable: Boolean, tEventNs: Long, nowNs: () -> Long): BuiltState {
        val kept = ArrayList<Kept>(64)
        val absorbed = HashSet<RawNode>()
        var loading = snap.recentWebViewChange
        val screenArea = snap.screenW.toLong() * snap.screenH.toLong()

        snap.windows.forEachIndexed { w, window ->
            val stack = ArrayDeque<RawNode>()
            stack.addLast(window.root)
            var visited = 0
            while (stack.isNotEmpty() && visited < MAX_VISIT) {
                val node = stack.removeLast()
                visited++
                if (!node.visible) continue
                for (i in node.children.indices.reversed()) stack.addLast(node.children[i])
                if (LoadingHeuristics.nodeSaysLoading(node)) loading = true
                if (node.area == 0L) continue
                if (node in absorbed) continue

                var label = if (node.password) "" else clean(node.text)
                val desc = clean(node.desc)
                if (node.actionable) {
                    if (label.isEmpty() && desc.isEmpty() && canAbsorb(node, screenArea)) {
                        val parts = ArrayList<RawNode>(4)
                        collectTextDescendants(node, parts)
                        if (parts.size in 1..MAX_ABSORB) {
                            label = joinLabels(parts)
                            absorbed.addAll(parts)
                        }
                    }
                    kept.add(Kept(node, w, label, desc, kept.size))
                } else if (label.isNotEmpty() || desc.isNotEmpty()) {
                    kept.add(Kept(node, w, label, desc, kept.size))
                }
            }
        }

        // A switch or checkbox with no label of its own takes the first label of its row.
        val byRaw = HashMap<RawNode, Kept>(kept.size * 2)
        for (k in kept) byRaw[k.raw] = k
        for (k in kept) {
            if (!k.raw.checkable || k.label.isNotEmpty() || k.desc.isNotEmpty()) continue
            var p = k.raw.parent
            var hops = 0
            while (p != null && hops < 2) {
                val row = byRaw[p]
                if (row != null && row.label.isNotEmpty()) {
                    k.label = row.label.substringBefore(LABEL_SEP)
                    break
                }
                p = p.parent
                hops++
            }
        }

        val session = ids.begin(snap.pkg, snap.activity)
        val multiWindow = snap.windows.size > 1
        val handles = HashMap<String, RawNode>(kept.size * 2)
        val nodes = ArrayList<UiNode>(kept.size)
        val rank = ArrayList<Pair<UiNode, Kept>>(kept.size)
        for (k in kept) {
            val r = k.raw
            val x1 = norm(r.left, snap.screenW)
            val y1 = norm(r.top, snap.screenH)
            val x2 = norm(r.right, snap.screenW)
            val y2 = norm(r.bottom, snap.screenH)
            if (x2 <= x1 || y2 <= y1) continue
            val rid = shortRid(r.rid)
            val idLabel = if (k.label.isNotEmpty()) k.label else k.desc
            val id = session.idFor(r.pkg, rid, r.className.orEmpty(), idLabel, x1, y1, x2, y2)
            val node = UiNode(
                id = id,
                role = roleOf(r),
                text = k.label,
                desc = if (k.desc == k.label) "" else k.desc,
                rid = rid,
                x1 = x1, y1 = y1, x2 = x2, y2 = y2,
                flags = flagsOf(r),
                window = if (multiWindow) k.window else -1,
            )
            handles[id] = r
            rank.add(node to k)
        }

        var trunc = false
        if (rank.size > MAX_NODES) {
            trunc = true
            val keep = rank
                .sortedWith(
                    compareByDescending<Pair<UiNode, Kept>> { it.second.raw.actionable }
                        .thenByDescending { it.second.raw.area }
                        .thenBy { it.second.order }
                )
                .take(MAX_NODES)
                .sortedBy { it.second.order }
            for ((node, _) in keep) nodes.add(node)
            val keptIds = nodes.mapTo(HashSet()) { it.id }
            handles.keys.retainAll(keptIds)
        } else {
            for ((node, _) in rank) nodes.add(node)
        }

        val state = ScreenState(
            seq = seq,
            pkg = snap.pkg,
            act = shortActivity(snap.pkg, snap.activity),
            ime = snap.imeVisible,
            rot = snap.rotation,
            stable = stable,
            loading = loading,
            trunc = trunc,
            tEventNs = tEventNs,
            tReadyNs = nowNs(),
            nodes = nodes,
        )
        return BuiltState(state, handles, snap.windows, snap.screenW, snap.screenH)
    }

    companion object {
        const val MAX_NODES = 120
        const val MAX_TEXT = 80
        const val MAX_VISIT = 4000
        const val MAX_ABSORB = 4
        const val LABEL_SEP = "; "

        /** Trim, collapse whitespace, cap at [MAX_TEXT] chars. */
        fun clean(s: String?): String {
            if (s.isNullOrEmpty()) return ""
            val sb = StringBuilder(minOf(s.length, MAX_TEXT))
            var lastSpace = true
            for (ch in s) {
                val space = ch.isWhitespace()
                if (space) {
                    if (!lastSpace) sb.append(' ')
                } else {
                    sb.append(ch)
                }
                lastSpace = space
                if (sb.length >= MAX_TEXT + 1) break
            }
            var end = sb.length
            while (end > 0 && sb[end - 1] == ' ') end--
            return if (end > MAX_TEXT) sb.substring(0, MAX_TEXT) else sb.substring(0, end)
        }

        fun shortRid(rid: String?): String {
            if (rid.isNullOrEmpty()) return ""
            val i = rid.indexOf(":id/")
            return if (i >= 0) rid.substring(i + 4) else rid
        }

        fun shortActivity(pkg: String, activity: String): String =
            if (pkg.isNotEmpty() && activity.startsWith("$pkg.")) activity.substring(pkg.length) else activity

        fun norm(px: Int, size: Int): Int {
            if (size <= 0) return 0
            val v = (px.toLong() * 1000L + size / 2) / size
            return v.coerceIn(0L, 1000L).toInt()
        }

        fun roleOf(n: RawNode): String {
            val c = n.className.orEmpty()
            val simple = c.substringAfterLast('.')
            return when {
                n.editable -> "edit"
                simple.contains("Switch") || simple.contains("Toggle") -> "sw"
                n.checkable || simple.contains("CheckBox") || simple.contains("RadioButton") -> "chk"
                simple.contains("Tab") && !simple.contains("Table") -> "tab"
                n.scrollable || simple.contains("RecyclerView") || simple.contains("ListView") ||
                    simple.contains("ScrollView") || simple.contains("ViewPager") -> "list"
                simple.contains("Button") -> "btn"
                n.clickable || n.longClickable -> "btn"
                simple.contains("Image") -> "img"
                simple.contains("TextView") || simple == "Text" || n.ownLabel.isNotEmpty() -> "txt"
                else -> "other"
            }
        }

        fun flagsOf(n: RawNode): String {
            val sb = StringBuilder(6)
            if (n.clickable) sb.append('c')
            if (n.longClickable) sb.append('l')
            if (n.editable) sb.append('e')
            if (n.checkable) sb.append('k')
            if (n.checked) sb.append('K')
            if (n.scrollable) sb.append('s')
            if (n.focused) sb.append('F')
            if (!n.enabled) sb.append('x')
            if (n.password) sb.append('p')
            return sb.toString()
        }

        /**
         * The label a tap target shows to a person: its own text, or the texts inside it when it
         * is a clickable row without text of its own. Used by the builder and by the safety gate.
         */
        fun visibleLabel(n: RawNode): String {
            val own = n.ownLabel
            if (own.isNotEmpty() || n.password) return clean(own)
            val parts = ArrayList<RawNode>(4)
            collectTextDescendants(n, parts)
            return joinLabels(parts)
        }

        private fun canAbsorb(n: RawNode, screenArea: Long): Boolean =
            (n.clickable || n.longClickable || n.checkable) && !n.scrollable && !n.editable &&
                (screenArea <= 0 || n.area * 100 <= screenArea * 35)

        private fun collectTextDescendants(n: RawNode, out: MutableList<RawNode>) {
            for (c in n.children) {
                if (!c.visible) continue
                if (c.actionable) continue
                if (out.size > MAX_ABSORB) return
                if (c.ownLabel.isNotEmpty() && c.area > 0 && !c.password) out.add(c)
                collectTextDescendants(c, out)
            }
        }

        private fun joinLabels(parts: List<RawNode>): String {
            val sb = StringBuilder()
            val seen = HashSet<String>()
            for (p in parts) {
                val s = clean(p.ownLabel)
                if (s.isEmpty() || !seen.add(s)) continue
                if (sb.isNotEmpty()) sb.append(LABEL_SEP)
                sb.append(s)
            }
            return if (sb.length > MAX_TEXT) sb.substring(0, MAX_TEXT).trimEnd() else sb.toString()
        }
    }
}
