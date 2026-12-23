package dev.zenithblue.freefall.state

/**
 * Turns a [Snapshot] of the accessibility windows into a compact [ScreenState].
 * Pure Kotlin: no Android types, so it runs in plain JVM tests.
 */
class ScreenStateBuilder(private val ids: StableIdGen = StableIdGen()) {

    /**
     * Ids for a snapshot in which no app could be read: the moment between two screens when a
     * window is listed but has no content yet (DEVIATIONS item 85). [StableIdGen] forgets every
     * screen when the package changes, so giving it that moment's empty package made the ids of
     * the app on both sides of it start over. Such a snapshot gets its ids from here instead.
     */
    private val idsWithoutApp = StableIdGen()

    private class Kept(
        val raw: RawNode,
        val window: Int,
        var label: String,
        val desc: String,
        val order: Int,
        /** Set for the one node that stands for the whole keyboard. */
        val role: String? = null,
        /** Bounds in pixels when they are not the raw node's own (the keyboard marker). */
        val box: IntArray? = null,
    )

    fun build(snap: Snapshot, seq: Long, stable: Boolean, tEventNs: Long, nowNs: () -> Long): BuiltState {
        val kept = ArrayList<Kept>(64)
        val absorbed = HashSet<RawNode>()
        var loading = snap.recentWebViewChange
        val screenArea = snap.screenW.toLong() * snap.screenH.toLong()

        snap.windows.forEachIndexed { w, window ->
            if (window.type == RawWindow.TYPE_INPUT_METHOD) {
                // The keyboard's keys are never part of the state (09 §1): typing goes through
                // `type`, and a hundred one-letter nodes cost the model seconds per step.
                addKeyboard(window, w, kept, snap.screenW, snap.screenH)
                return@forEachIndexed
            }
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
                if (offScreen(node, snap.screenW, snap.screenH)) continue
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

        val duplicates = duplicateContainers(kept)

        val session = (if (snap.pkg.isEmpty()) idsWithoutApp else ids).begin(snap.pkg, snap.activity)
        val multiWindow = snap.windows.size > 1
        val handles = HashMap<String, RawNode>(kept.size * 2)
        val nodes = ArrayList<UiNode>(kept.size)
        val rank = ArrayList<Pair<UiNode, Kept>>(kept.size)
        for (k in kept) {
            if (k in duplicates) continue
            val r = k.raw
            val x1 = norm(k.box?.get(0) ?: r.left, snap.screenW)
            val y1 = norm(k.box?.get(1) ?: r.top, snap.screenH)
            val x2 = norm(k.box?.get(2) ?: r.right, snap.screenW)
            val y2 = norm(k.box?.get(3) ?: r.bottom, snap.screenH)
            if (x2 <= x1 || y2 <= y1) continue
            val rid = if (k.role != null) "" else shortRid(r.rid)
            val idLabel = if (k.label.isNotEmpty()) k.label else k.desc
            val id = session.idFor(r.pkg, rid, r.className.orEmpty(), idLabel, x1, y1, x2, y2)
            val node = UiNode(
                id = id,
                role = k.role ?: roleOf(r),
                text = k.label,
                desc = if (repeats(k.desc, k.label)) "" else k.desc,
                rid = rid,
                x1 = x1, y1 = y1, x2 = x2, y2 = y2,
                flags = if (k.role != null) "" else flagsOf(r),
                window = if (multiWindow) k.window else -1,
            )
            // The keyboard marker has no handle: it tells the model the keyboard is up, it is not a target.
            if (k.role == null) handles[id] = r
            rank.add(node to k)
        }

        var trunc = false
        val capped: List<Pair<UiNode, Kept>> = if (rank.size > MAX_NODES) {
            trunc = true
            rank
                .sortedWith(
                    compareByDescending<Pair<UiNode, Kept>> { it.second.raw.actionable }
                        .thenByDescending { it.second.raw.area }
                        .thenBy { it.second.order }
                )
                .take(MAX_NODES)
                .sortedBy { it.second.order }
        } else {
            rank
        }
        // The size the model pays for (09 §1): at most MAX_TOKENS for the whole screen.
        val fitted = StateBudget.fit(snap.pkg, capped.map { StateBudget.Item(it.first, it.second.raw.area, it.second.order) })
        if (fitted.cut) trunc = true
        nodes.addAll(fitted.nodes)
        if (trunc) {
            val keptIds = nodes.mapTo(HashSet()) { it.id }
            handles.keys.retainAll(keptIds)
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

        /** Longest `t` or `d` of a node (09 §1). The safety gate keeps reading [SAFETY_TEXT] chars. */
        const val MAX_TEXT = 60
        const val SAFETY_TEXT = 80
        const val MAX_SUGGESTIONS = 3
        const val MAX_SUGGESTION_CHARS = 30
        const val MAX_VISIT = 4000
        const val MAX_ABSORB = 4
        const val LABEL_SEP = "; "

        /** Trim, collapse whitespace, cap at [max] chars (UTF-16 units; half an emoji at the cut goes too, [Texts.cut]). */
        fun clean(s: String?, max: Int = MAX_TEXT): String {
            if (s.isNullOrEmpty()) return ""
            val sb = StringBuilder(minOf(s.length, max))
            var lastSpace = true
            for (ch in s) {
                val space = ch.isWhitespace()
                if (space) {
                    if (!lastSpace) sb.append(' ')
                } else {
                    sb.append(ch)
                }
                lastSpace = space
                if (sb.length >= max + 1) break
            }
            var end = sb.length
            while (end > 0 && sb[end - 1] == ' ') end--
            return if (end > max) Texts.cut(sb, max) else sb.substring(0, end)
        }

        /** True when a description only says again what the text says (09 §1). */
        fun repeats(desc: String, label: String): Boolean {
            if (desc.isEmpty()) return false
            if (desc.equals(label, ignoreCase = true)) return true
            return label.split(LABEL_SEP).any { it.equals(desc, ignoreCase = true) }
        }

        private fun offScreen(n: RawNode, screenW: Int, screenH: Int): Boolean =
            screenW > 0 && screenH > 0 && (n.right <= 0 || n.bottom <= 0 || n.left >= screenW || n.top >= screenH)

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
            if (own.isNotEmpty() || n.password) return clean(own, SAFETY_TEXT)
            val parts = ArrayList<RawNode>(4)
            collectTextDescendants(n, parts)
            return joinLabels(parts, SAFETY_TEXT)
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

        private fun joinLabels(parts: List<RawNode>, max: Int = MAX_TEXT): String {
            val sb = StringBuilder()
            val seen = HashSet<String>()
            for (p in parts) {
                val s = clean(p.ownLabel, max)
                if (s.isEmpty() || !seen.add(s)) continue
                if (sb.isNotEmpty()) sb.append(LABEL_SEP)
                sb.append(s)
            }
            return if (sb.length > max) Texts.cut(sb, max).trimEnd() else sb.toString()
        }

        /**
         * The keyboard window as at most one node with role `ime` over the area its keys take,
         * plus its suggestion strip when that shows one to [MAX_SUGGESTIONS] words.
         */
        private fun addKeyboard(window: RawWindow, w: Int, kept: MutableList<Kept>, screenW: Int, screenH: Int) {
            val parts = ArrayList<RawNode>(64)
            val stack = ArrayDeque<RawNode>()
            stack.addLast(window.root)
            var visited = 0
            while (stack.isNotEmpty() && visited < MAX_VISIT) {
                val n = stack.removeLast()
                visited++
                if (!n.visible) continue
                for (i in n.children.indices.reversed()) stack.addLast(n.children[i])
                if (n.area == 0L || offScreen(n, screenW, screenH)) continue
                if (n.children.isEmpty() && (n.actionable || n.ownLabel.isNotEmpty())) parts.add(n)
            }
            if (parts.isEmpty()) return
            // The window itself is often as large as the screen; the keys say where the keyboard is.
            val box = intArrayOf(parts.minOf { it.left }, parts.minOf { it.top }, parts.maxOf { it.right }, parts.maxOf { it.bottom })
            kept.add(Kept(window.root, w, "keyboard", "", kept.size, role = "ime", box = box))
            val words = suggestions(parts, box)
            for (n in words) kept.add(Kept(n, w, clean(n.ownLabel), "", kept.size))
        }

        /** Words offered above the keys: by resource id when the keyboard names its strip, else by place. */
        private fun suggestions(parts: List<RawNode>, box: IntArray): List<RawNode> {
            fun inStrip(n: RawNode): Boolean {
                var p: RawNode? = n
                var hops = 0
                while (p != null && hops < 4) {
                    val rid = p.rid.orEmpty().lowercase()
                    if ("suggest" in rid || "candidate" in rid || "prediction" in rid) return true
                    p = p.parent
                    hops++
                }
                return false
            }
            // A suggested word is written out as text. A key in the strip (voice input, settings)
            // only has a description, and a notice the keyboard shows there is a whole sentence.
            fun word(n: RawNode): Boolean {
                val s = n.text?.trim().orEmpty()
                return s.length in 2..MAX_SUGGESTION_CHARS && s.any { it.isLetter() } && !n.password && !n.editable
            }
            val named = parts.filter { word(it) && inStrip(it) }
            val found = if (named.isNotEmpty()) {
                named
            } else {
                // The top band of the keyboard, when it holds words and not a row of keys.
                val band = box[1] + (box[3] - box[1]) * 15 / 100
                val top = parts.filter { it.top < band && !it.text.isNullOrBlank() }
                if (top.all { word(it) }) top else emptyList()
            }
            return if (found.size in 1..MAX_SUGGESTIONS) found else emptyList()
        }

        /**
         * Containers that say nothing a node inside them does not say: no label, the same
         * bounds as a kept descendant, and no way to act on them that the descendant lacks.
         */
        private fun duplicateContainers(kept: List<Kept>): Set<Kept> {
            val byBounds = HashMap<List<Int>, MutableList<Kept>>()
            for (k in kept) {
                if (k.role != null) continue
                val r = k.raw
                byBounds.getOrPut(listOf(k.window, r.left, r.top, r.right, r.bottom)) { ArrayList(2) }.add(k)
            }
            val out = HashSet<Kept>()
            for (group in byBounds.values) {
                if (group.size < 2) continue
                for (outer in group) {
                    if (outer.label.isNotEmpty() || outer.desc.isNotEmpty()) continue
                    val o = outer.raw
                    val covered = group.any { inner ->
                        val i = inner.raw
                        inner !== outer && inner !in out && isAncestor(o, i) &&
                            (!o.clickable || i.clickable) && (!o.longClickable || i.longClickable) &&
                            (!o.scrollable || i.scrollable) && (!o.checkable || i.checkable) && (!o.editable || i.editable)
                    }
                    if (covered) out.add(outer)
                }
            }
            return out
        }

        private fun isAncestor(a: RawNode, of: RawNode): Boolean {
            var p = of.parent
            var hops = 0
            while (p != null && hops < 60) {
                if (p === a) return true
                p = p.parent
                hops++
            }
            return false
        }
    }
}
