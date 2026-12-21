package dev.zenithblue.freefall.a11y

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.zenithblue.freefall.state.RawNode
import dev.zenithblue.freefall.state.RawWindow

/** Copies the live accessibility windows into plain [RawNode] trees. Build thread only. */
object NodeWalker {
    const val MAX_DEPTH = 60
    const val MAX_NODES = 3000
    private const val MAX_TEXT = 200

    class Result(
        val windows: List<RawWindow>,
        val pkg: String,
        val imeVisible: Boolean,
        val hasWebView: Boolean,
        /**
         * An application window was listed but could not be read, or no application window
         * had anything in it: the app is probably still coming up ([Relook]).
         */
        val incomplete: Boolean = false,
    )

    private class Walk {
        var count = 0
        var webView = false
        val rect = Rect()
    }

    fun walk(service: AccessibilityService, screenW: Int, screenH: Int): Result {
        val out = ArrayList<RawWindow>(4)
        var ime = false
        var hasWeb = false
        var activePkg: String? = null
        var focusedPkg: String? = null
        var firstAppPkg: String? = null
        var unreadApp = false
        var appWithContent = false
        val screenArea = screenW.toLong() * screenH.toLong()
        val bounds = Rect()
        val windows: List<AccessibilityWindowInfo> = try {
            service.windows ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }

        for (w in windows) {
            val type = w.type
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) ime = true
            val mapped = mapWindowType(type)
            if (mapped < 0) continue
            if (type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                // Keep system dialogs and the open notification shade, skip status and nav bars.
                w.getBoundsInScreen(bounds)
                val area = bounds.width().toLong() * bounds.height().toLong()
                if (!w.isFocused && !w.isActive && area * 4 < screenArea) continue
            }
            val root = try {
                w.root
            } catch (e: Exception) {
                null
            }
            if (root == null) {
                // Listed, but its content is not there (yet).
                if (type == AccessibilityWindowInfo.TYPE_APPLICATION) unreadApp = true
                continue
            }
            val pkg = root.packageName?.toString().orEmpty()
            val walk = Walk()
            val raw = convert(root, pkg, 0, walk)
            if (walk.webView) hasWeb = true
            out.add(RawWindow(raw, pkg, mapped, w.isFocused))
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION && walk.count > 1) appWithContent = true
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                if (firstAppPkg == null) firstAppPkg = pkg
                if (w.isActive && activePkg == null) activePkg = pkg
                if (w.isFocused && focusedPkg == null) focusedPkg = pkg
            }
        }

        if (out.isEmpty()) {
            val root = try {
                service.rootInActiveWindow
            } catch (e: Exception) {
                null
            }
            if (root != null) {
                val pkg = root.packageName?.toString().orEmpty()
                val walk = Walk()
                out.add(RawWindow(convert(root, pkg, 0, walk), pkg, RawWindow.TYPE_APPLICATION, true))
                hasWeb = walk.webView
                firstAppPkg = pkg
                if (walk.count > 1) appWithContent = true
            }
        }

        val pkg = activePkg ?: focusedPkg ?: firstAppPkg ?: out.firstOrNull()?.pkg ?: ""
        return Result(out, pkg, ime, hasWeb, incomplete = unreadApp || !appWithContent)
    }

    /**
     * Which windows are read at all. Accessibility overlays are left out, and that is what
     * keeps Freefall's own bar, drawings and review sheet out of the state the model gets
     * (docs/08 §9), however visible they are to TalkBack. Returns -1 for a window to skip.
     */
    fun mapWindowType(type: Int): Int = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> RawWindow.TYPE_APPLICATION
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> RawWindow.TYPE_INPUT_METHOD
        AccessibilityWindowInfo.TYPE_SYSTEM -> RawWindow.TYPE_SYSTEM
        else -> -1 // our own overlays, magnification, split-screen divider
    }

    private fun convert(n: AccessibilityNodeInfo, windowPkg: String, depth: Int, walk: Walk): RawNode {
        n.getBoundsInScreen(walk.rect)
        val cls = n.className?.toString()
        val nodePkg = n.packageName?.toString()
        val isWeb = cls == "android.webkit.WebView"
        if (isWeb) walk.webView = true
        val raw = RawNode(
            className = cls,
            rid = n.viewIdResourceName,
            text = cut(n.text),
            desc = cut(n.contentDescription),
            left = walk.rect.left,
            top = walk.rect.top,
            right = walk.rect.right,
            bottom = walk.rect.bottom,
            clickable = n.isClickable,
            longClickable = n.isLongClickable,
            editable = n.isEditable,
            checkable = n.isCheckable,
            checked = n.isChecked,
            scrollable = n.isScrollable,
            focusable = n.isFocusable,
            focused = n.isFocused,
            enabled = n.isEnabled,
            password = n.isPassword,
            visible = n.isVisibleToUser,
            indeterminateProgress = cls != null && cls.endsWith("ProgressBar") && n.rangeInfo == null,
            webView = isWeb,
            pkg = if (nodePkg != null && nodePkg != windowPkg) nodePkg else null,
            handle = n,
        )
        walk.count++
        if (raw.visible && depth < MAX_DEPTH) {
            val childCount = n.childCount
            for (i in 0 until childCount) {
                if (walk.count >= MAX_NODES) break
                val child = try {
                    n.getChild(i)
                } catch (e: Exception) {
                    null
                } ?: continue
                raw.add(convert(child, windowPkg, depth + 1, walk))
            }
        }
        return raw
    }

    private fun cut(cs: CharSequence?): String? {
        if (cs == null) return null
        return if (cs.length > MAX_TEXT) cs.subSequence(0, MAX_TEXT).toString() else cs.toString()
    }
}
