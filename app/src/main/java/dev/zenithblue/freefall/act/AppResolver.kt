package dev.zenithblue.freefall.act

/** One entry of the launcher: what the user sees as an app. */
data class AppEntry(val label: String, val pkg: String, val activity: String? = null)

sealed class AppMatch {
    data class One(val app: AppEntry) : AppMatch()

    /** More than one app carries this name. The caller must not guess. */
    data class Many(val candidates: List<AppEntry>) : AppMatch()

    /** No app carries this name. [similar] are apps whose name contains it, or the other way round. */
    data class None(val similar: List<AppEntry>) : AppMatch()
}

/**
 * Finds the app an `open_app` by name means (docs/04): the label exactly as the launcher shows
 * it wins; otherwise the label without regard to case. Never a partial match: opening the
 * wrong app is worse than answering `bad_action` with the candidates. Plain Kotlin, unit tested.
 */
object AppResolver {
    const val MAX_CANDIDATES = 8

    fun resolve(name: String, apps: List<AppEntry>): AppMatch {
        val q = name.trim()
        if (q.isEmpty()) return AppMatch.None(emptyList())
        // An app may have several launcher entries; one per package and label is enough.
        val unique = apps.distinctBy { it.pkg to it.label }
        val exact = unique.filter { it.label == q }.distinctBy { it.pkg }
        if (exact.size == 1) return AppMatch.One(exact[0])
        if (exact.size > 1) return AppMatch.Many(exact.take(MAX_CANDIDATES))
        val loose = unique.filter { it.label.equals(q, ignoreCase = true) }.distinctBy { it.pkg }
        if (loose.size == 1) return AppMatch.One(loose[0])
        if (loose.size > 1) return AppMatch.Many(loose.take(MAX_CANDIDATES))
        val similar = unique.filter {
            it.label.isNotEmpty() && (it.label.contains(q, ignoreCase = true) || q.contains(it.label, ignoreCase = true))
        }
        return AppMatch.None(similar.sortedBy { it.label.lowercase() }.take(MAX_CANDIDATES))
    }
}
