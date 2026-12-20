package dev.zenithblue.freefall.state

/**
 * Gives every element a short id "eN" that stays the same across rebuilds of the same screen.
 *
 * Key = (node package if foreign, rid, className, first 40 chars of the label, occurrence index
 * among nodes with that same rid/class/label). Elements that have neither a rid nor a label have
 * nothing else to tell them apart, so only for those a coarse bounds bucket (50/1000) is added.
 * See docs/DEVIATIONS.md for why the bucket is not part of every key.
 *
 * One LRU (size [capacity]) per (package, activity). Everything is dropped when the package changes.
 * Not thread safe: call from the build thread only.
 */
class StableIdGen(
    private val capacity: Int = 500,
    private val maxScreens: Int = 16,
) {
    internal class Screen(capacity: Int) {
        var next = 1
        val lru = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean =
                size > capacity
        }
    }

    private var currentPkg: String? = null
    private val screens = object : LinkedHashMap<String, Screen>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Screen>?): Boolean =
            size > maxScreens
    }

    /** Starts one build. Ids handed out by the returned session are unique within it. */
    fun begin(pkg: String, activity: String): Session {
        if (pkg != currentPkg) {
            screens.clear()
            currentPkg = pkg
        }
        val screen = screens.getOrPut(activity) { Screen(capacity) }
        return Session(screen)
    }

    inner class Session internal constructor(private val screen: Screen) {
        private val seen = HashMap<String, Int>()

        fun idFor(
            nodePkg: String?,
            rid: String,
            className: String,
            label: String,
            x1: Int,
            y1: Int,
            x2: Int,
            y2: Int,
        ): String {
            val sb = StringBuilder(96)
            if (!nodePkg.isNullOrEmpty()) sb.append(nodePkg)
            sb.append('|').append(rid).append('|').append(className).append('|')
            sb.append(if (label.length > LABEL_CHARS) label.substring(0, LABEL_CHARS) else label)
            if (rid.isEmpty() && label.isEmpty()) {
                sb.append('|')
                    .append((x1 + x2) / 2 / BUCKET).append(',')
                    .append((y1 + y2) / 2 / BUCKET).append(',')
                    .append((x2 - x1) / BUCKET).append(',')
                    .append((y2 - y1) / BUCKET)
            }
            val base = sb.toString()
            val ordinal = seen[base] ?: 0
            seen[base] = ordinal + 1
            val key = "$base#$ordinal"
            val existing = screen.lru[key]
            if (existing != null) return "e$existing"
            val n = screen.next++
            screen.lru[key] = n
            return "e$n"
        }
    }

    companion object {
        const val LABEL_CHARS = 40
        const val BUCKET = 50
    }
}
