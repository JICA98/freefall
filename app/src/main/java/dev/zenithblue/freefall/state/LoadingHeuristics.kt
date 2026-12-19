package dev.zenithblue.freefall.state

/** Cheap signs that the screen is still loading (spec 03 §5). */
object LoadingHeuristics {
    const val WEBVIEW_QUIET_NS = 300_000_000L

    private val words = Regex("loading|please wait", RegexOption.IGNORE_CASE)

    fun nodeSaysLoading(n: RawNode): Boolean {
        if (!n.visible) return false
        if (n.indeterminateProgress) return true
        val t = n.text
        if (!t.isNullOrEmpty() && t.length <= 200 && words.containsMatchIn(t)) return true
        return false
    }

    /** True when a WebView is on screen and its content changed within the last 300 ms. */
    fun recentWebViewChange(hasWebView: Boolean, lastContentChangeNs: Long, nowNs: Long): Boolean =
        hasWebView && lastContentChangeNs > 0 && nowNs - lastContentChangeNs < WEBVIEW_QUIET_NS
}
