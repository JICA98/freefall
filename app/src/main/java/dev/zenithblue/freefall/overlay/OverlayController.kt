package dev.zenithblue.freefall.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.zenithblue.freefall.BuildConfig
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.R
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.safety.ConfirmCoordinator

/**
 * The agent's on-screen presence (spec 03 §11), all in TYPE_ACCESSIBILITY_OVERLAY windows:
 *  - a full-screen canvas that can never be touched (pointer dot, highlight box);
 *  - the status pill, the only part that takes taps;
 *  - a 1×1 px window that hears every touch outside itself, so a user touch pauses the agent;
 *  - the confirm sheet, shown only while a risky action waits for approval.
 * Every public method may be called from any thread.
 */
class OverlayController(
    private val service: AccessibilityService,
    private val h: Harness,
) : ConfirmCoordinator.Ui {
    private val main = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var canvas: OverlayView? = null
    private var pill: TextView? = null
    private var watcher: View? = null
    private var sheet: View? = null
    private var sheetText: TextView? = null
    private var sheetBase = ""
    private var sheetEndsAt = 0L

    private var state = AgentState.RUNNING
    private var latencyMs = -1L
    private var said: String? = null

    /** Time of the last touch that landed on one of our own windows (pill, sheet). */
    @Volatile
    private var lastOwnTouchNs = 0L

    @Volatile
    var status: String = "not attached"
        private set

    private val clearSaid = Runnable {
        said = null
        renderPill()
    }
    private val tickSheet = object : Runnable {
        override fun run() {
            val text = sheetText ?: return
            val left = ((sheetEndsAt - SystemClock.elapsedRealtime()) / 100L).coerceAtLeast(0L) / 10.0
            text.text = "$sheetBase\nCancelling in $left s unless allowed."
            main.postDelayed(this, 100)
        }
    }

    fun attach() = main.post {
        try {
            val c = OverlayView(service)
            wm.addView(c, canvasParams())
            canvas = c
            track(c)

            val p = TextView(service).apply {
                setBackgroundResource(R.drawable.pill_bg)
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                val pad = dp(10)
                setPadding(pad, dp(5), pad, dp(5))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                setOnTouchListener { _, e ->
                    if (e.actionMasked == MotionEvent.ACTION_DOWN) lastOwnTouchNs = SystemClock.elapsedRealtimeNanos()
                    false
                }
                setOnClickListener { onPillTapped() }
            }
            wm.addView(p, pillParams())
            pill = p
            track(p)

            val w = View(service).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                setOnTouchListener { _, e ->
                    if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) onOutsideTouch()
                    false
                }
            }
            wm.addView(w, watcherParams())
            watcher = w
            track(w)
            status = "attached"
            renderPill()
        } catch (e: Exception) {
            status = "failed: ${e.javaClass.simpleName}"
        }
    }

    fun detach() = main.post {
        main.removeCallbacks(tickSheet)
        main.removeCallbacks(clearSaid)
        for (v in listOf(canvas, pill, watcher, sheet)) {
            if (v != null) {
                untrack(v)
                try {
                    wm.removeViewImmediate(v)
                } catch (e: Exception) {
                    // not attached
                }
            }
        }
        canvas = null
        pill = null
        watcher = null
        sheet = null
        sheetText = null
        status = "not attached"
    }

    fun setState(s: AgentState) = main.post {
        state = s
        renderPill()
    }

    fun setLatency(ms: Long) = main.post {
        latencyMs = ms
        renderPill()
    }

    /** `say{text}`: shown in the pill for three seconds. */
    fun say(text: String) = main.post {
        said = text
        renderPill()
        main.removeCallbacks(clearSaid)
        main.postDelayed(clearSaid, SAY_MS)
    }

    fun pointer(xPx: Float, yPx: Float) = main.post { canvas?.showPointer(xPx, yPx) }

    fun highlight(r: Rect, ms: Long) = main.post {
        canvas?.showHighlight(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), ms)
    }

    // ---- confirm sheet -----------------------------------------------------------------

    override fun show(reason: String, text: String, countdownMs: Long) {
        main.post {
            removeSheet()
            // Adding a window fires window events; they are ours, not the user's.
            h.arbiter.markSelf(500)
            val label = TextView(service).apply {
                setTextColor(0xFFFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            }
            val cancel = Button(service).apply {
                setText(R.string.confirm_cancel)
                setOnClickListener { h.confirm.onUser(false) }
            }
            val allow = Button(service).apply {
                setText(R.string.confirm_allow)
                setOnClickListener { h.confirm.onUser(true) }
            }
            val buttons = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                addView(cancel)
                addView(allow)
            }
            val root = object : LinearLayout(service) {
                override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN) lastOwnTouchNs = SystemClock.elapsedRealtimeNanos()
                    return super.dispatchTouchEvent(ev)
                }
            }.apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.sheet_bg)
                val pad = dp(20)
                setPadding(pad, pad, pad, pad)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(label)
                addView(buttons)
            }
            try {
                wm.addView(root, sheetParams())
                sheet = root
                track(root)
                sheetText = label
                sheetBase = "The agent wants to act on “${text.take(60)}” (matched: $reason)."
                sheetEndsAt = SystemClock.elapsedRealtime() + countdownMs
                tickSheet.run()
                debugBounds("sheet: cancel, allow", cancel, allow)
            } catch (e: Exception) {
                h.timeline.add("overlay", "confirm sheet failed: ${e.javaClass.simpleName}")
            }
        }
    }

    override fun hide() {
        main.post { removeSheet() }
    }

    private fun removeSheet() {
        main.removeCallbacks(tickSheet)
        val s = sheet ?: return
        h.arbiter.markSelf(500)
        untrack(s)
        try {
            wm.removeViewImmediate(s)
        } catch (e: Exception) {
            // already gone
        }
        sheet = null
        sheetText = null
    }

    // ---- our own windows ---------------------------------------------------------------

    private val windowIds = HashMap<View, Int>()

    /**
     * Remembers the accessibility window id of an overlay window, so the service can ignore
     * the events that our own text updates and button clicks produce.
     */
    private fun track(root: View) {
        root.post {
            try {
                val id = root.createAccessibilityNodeInfo().windowId
                if (id != -1) {
                    windowIds[root] = id
                    h.ownWindowIds.add(id)
                }
            } catch (e: Exception) {
                // Without the id the events are merely redundant rebuilds.
            }
        }
    }

    private fun untrack(root: View) {
        val id = windowIds.remove(root) ?: return
        h.ownWindowIds.remove(id)
    }

    // ---- touches -----------------------------------------------------------------------

    /**
     * ACTION_OUTSIDE arrives for every touch that starts outside the 1×1 watcher, also for
     * touches on our own pill and sheet. Those report themselves through [lastOwnTouchNs], but
     * the two events can arrive in either order, so decide a moment later.
     */
    private fun onOutsideTouch() {
        val t = SystemClock.elapsedRealtimeNanos()
        main.postDelayed({
            val own = lastOwnTouchNs
            if (own == 0L || kotlin.math.abs(own - t) > OWN_TOUCH_WINDOW_NS) h.arbiter.onUserTouch(t)
        }, OWN_TOUCH_DELAY_MS)
    }

    private fun onPillTapped() {
        when (h.arbiter.state) {
            AgentState.PAUSED_BY_USER -> h.arbiter.resumeByUser()
            AgentState.STOPPED -> h.openMainActivity()
            AgentState.RUNNING -> Unit
        }
    }

    private fun renderPill() {
        val p = pill ?: return
        val base = when (state) {
            AgentState.RUNNING -> service.getString(R.string.pill_running)
            AgentState.PAUSED_BY_USER -> service.getString(R.string.pill_paused)
            AgentState.STOPPED -> service.getString(R.string.pill_stopped)
        }
        val s = said
        p.text = when {
            s != null -> s
            latencyMs >= 0 && state == AgentState.RUNNING -> "$base · $latencyMs ms"
            else -> base
        }
        if (base != loggedPill) {
            loggedPill = base
            debugBounds("pill: $base", p)
        }
    }

    private var loggedPill = ""

    /**
     * Debug builds only: writes where one of our views is on screen to logcat, once it has been
     * laid out. Nothing of ours is in the accessibility tree, so this is how
     * tools/device_test.py finds the pill and the sheet's buttons.
     */
    private fun debugBounds(label: String, vararg views: View) {
        if (!BuildConfig.DEBUG) return
        main.postDelayed({
            val sb = StringBuilder(label)
            val xy = IntArray(2)
            for (v in views) {
                if (!v.isAttachedToWindow) return@postDelayed
                v.getLocationOnScreen(xy)
                sb.append(" [").append(xy[0]).append(',').append(xy[1]).append(',')
                    .append(xy[0] + v.width).append(',').append(xy[1] + v.height).append(']')
            }
            Log.i(Harness.LOG_TAG, sb.toString())
        }, DEBUG_BOUNDS_DELAY_MS)
    }

    // ---- window params -----------------------------------------------------------------

    private fun dp(v: Int): Int = (v * service.resources.displayMetrics.density + 0.5f).toInt()

    private fun canvasParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        title = "Freefall canvas"
    }

    private fun pillParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        y = dp(4)
        title = "Freefall status"
    }

    private fun watcherParams() = WindowManager.LayoutParams(
        1,
        1,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        title = "Freefall touch watcher"
    }

    private fun sheetParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.BOTTOM
        title = "Freefall confirm"
    }

    companion object {
        const val SAY_MS = 3000L
        const val OWN_TOUCH_DELAY_MS = 40L
        const val OWN_TOUCH_WINDOW_NS = 150_000_000L
        const val DEBUG_BOUNDS_DELAY_MS = 200L
    }
}
