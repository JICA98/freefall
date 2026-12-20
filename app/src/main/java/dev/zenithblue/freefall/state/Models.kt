package dev.zenithblue.freefall.state

/**
 * Plain snapshot of one accessibility node. It carries no Android types (except the opaque
 * [handle]), so the whole state pipeline can be unit tested on the JVM.
 */
class RawNode(
    val className: String? = null,
    /** Full viewIdResourceName, e.g. "com.android.settings:id/search_action_bar". */
    val rid: String? = null,
    val text: String? = null,
    val desc: String? = null,
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val editable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val scrollable: Boolean = false,
    val focusable: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val password: Boolean = false,
    val visible: Boolean = true,
    /** ProgressBar with no range info (a spinner). */
    val indeterminateProgress: Boolean = false,
    val webView: Boolean = false,
    /** Package of the node when it differs from the window's package, else null. */
    val pkg: String? = null,
    /** Opaque reference to the live node (AccessibilityNodeInfo on device, null in tests). */
    val handle: Any? = null,
) {
    var parent: RawNode? = null
        private set
    val children: MutableList<RawNode> = ArrayList(0)

    fun add(child: RawNode): RawNode {
        child.parent = this
        children.add(child)
        return this
    }

    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Long get() = if (width <= 0 || height <= 0) 0L else width.toLong() * height.toLong()

    /** Trimmed text, or the content description when there is no text. */
    val ownLabel: String
        get() {
            val t = text?.trim().orEmpty()
            return if (t.isNotEmpty()) t else desc?.trim().orEmpty()
        }

    /** True when the node can be the target of an action by itself. */
    val actionable: Boolean
        get() = clickable || longClickable || editable || checkable || scrollable
}

class RawWindow(
    val root: RawNode,
    val pkg: String,
    val type: Int = TYPE_APPLICATION,
    val focused: Boolean = false,
) {
    companion object {
        const val TYPE_APPLICATION = 1
        const val TYPE_INPUT_METHOD = 2
        const val TYPE_SYSTEM = 3
    }
}

/** Everything one build needs, captured at one moment. */
class Snapshot(
    val windows: List<RawWindow>,
    val pkg: String,
    val activity: String,
    val screenW: Int,
    val screenH: Int,
    val rotation: Int = 0,
    val imeVisible: Boolean = false,
    /** A WebView content-changed event arrived within the last 300 ms. */
    val recentWebViewChange: Boolean = false,
)

/** One element of a ScreenState, exactly the fields of docs/04-protocol.md. */
data class UiNode(
    val id: String,
    val role: String,
    val text: String = "",
    val desc: String = "",
    val rid: String = "",
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val flags: String = "",
    /** Window index, or -1 when the state has one window only. */
    val window: Int = -1,
)

data class ScreenState(
    val seq: Long,
    val pkg: String,
    val act: String,
    val ime: Boolean,
    val rot: Int,
    val stable: Boolean,
    val loading: Boolean,
    val trunc: Boolean,
    val tEventNs: Long,
    val tReadyNs: Long,
    val nodes: List<UiNode>,
) {
    val n: Int get() = nodes.size
}

/** A ScreenState plus what is needed to act on it; never serialized. */
class BuiltState(
    val state: ScreenState,
    /** eN -> the live node behind it. */
    val handles: Map<String, RawNode>,
    val windows: List<RawWindow>,
    val screenW: Int,
    val screenH: Int,
) {
    fun withState(s: ScreenState) = BuiltState(s, handles, windows, screenW, screenH)
}
