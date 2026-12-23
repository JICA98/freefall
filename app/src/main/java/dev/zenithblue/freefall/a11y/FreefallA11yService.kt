package dev.zenithblue.freefall.a11y

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import dev.zenithblue.freefall.BuildConfig
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.arbiter.UiEvent
import dev.zenithblue.freefall.bench.ReactBench
import dev.zenithblue.freefall.state.LoadingHeuristics
import dev.zenithblue.freefall.state.ScreenStateBuilder
import dev.zenithblue.freefall.state.Snapshot
import dev.zenithblue.freefall.state.StateHub
import java.util.concurrent.ConcurrentHashMap

/**
 * The eyes and hands of the harness. Events arrive on the main thread, are timestamped and
 * debounced; the tree walk and the ScreenState build run on their own thread (spec 03 §2).
 */
class FreefallA11yService : AccessibilityService() {
    private var harness: Harness? = null
    private var buildThread: HandlerThread? = null
    private var buildHandler: Handler? = null
    private val buildRunnable = Runnable { build() }
    private val builder = ScreenStateBuilder()
    private val relook = Relook()
    private val metrics = DisplayMetrics()
    private var displayManager: DisplayManager? = null

    /** Last activity class seen per package, from WINDOW_STATE_CHANGED. */
    private val activityByPkg = ConcurrentHashMap<String, String>()
    private val isActivityCache = ConcurrentHashMap<String, Boolean>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val thread = HandlerThread("ff-build").apply { start() }
        buildThread = thread
        buildHandler = Handler(thread.looper)
        val h = Harness(this)
        harness = h
        Harness.instance = h
        h.start()
        requestBuild()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val h = harness ?: return
        if (event == null) return
        // The pill, the confirm sheet and the canvas are ours: not a screen change, not the user.
        if (h.ownWindowIds.contains(event.windowId)) return
        val now = SystemClock.elapsedRealtimeNanos()
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) trackActivity(event)
        val wasRunning = h.arbiter.state == AgentState.RUNNING
        h.arbiter.onUiEvent(kindOf(type), now)
        if (BuildConfig.DEBUG && wasRunning && h.arbiter.state == AgentState.PAUSED_BY_USER) {
            // Which event was taken for the user: the first thing to look at when the agent pauses itself.
            Log.i(
                Harness.LOG_TAG,
                "pause event: ${AccessibilityEvent.eventTypeToString(type)} pkg=${event.packageName} " +
                    "cls=${event.className} window=${event.windowId}",
            )
        }
        val delay = h.eventBuffer.onEvent(now, type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val handler = buildHandler ?: return
        handler.removeCallbacks(buildRunnable)
        handler.postDelayed(buildRunnable, delay)
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val h = harness ?: return false
        if (event == null || event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
        val now = SystemClock.elapsedRealtimeNanos()
        if (BuildConfig.DEBUG) Log.i(Harness.LOG_TAG, "key: ${KeyEvent.keyCodeToString(event.keyCode)} down")
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            h.arbiter.onVolumeDown(now)
        } else if (event.keyCode != KeyEvent.KEYCODE_VOLUME_UP && !h.overlay.typing) {
            // Any other hardware key is the user doing something, unless they are typing into
            // our own bar: that is talking to the agent, not taking over the app (docs/08 §2).
            h.arbiter.onUserTouch(now, "key")
        }
        return false // never swallow the user's keys
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Light or dark, or a rotation: the bar and the drawings follow.
        harness?.overlay?.applySettings()
    }

    override fun onInterrupt() {
        // Nothing to interrupt: we give no spoken or haptic feedback.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        val h = harness ?: return
        harness = null
        if (Harness.instance === h) Harness.instance = null
        buildHandler?.removeCallbacks(buildRunnable)
        buildThread?.quitSafely()
        buildThread = null
        buildHandler = null
        h.shutdown()
    }

    /** Builds a state now, without waiting for an event (first connect, `get_state`). */
    fun requestBuild() {
        val handler = buildHandler ?: return
        handler.removeCallbacks(buildRunnable)
        handler.post(buildRunnable)
    }

    /** Real display size in pixels, including the system bars. */
    fun displaySize(): Size {
        val dm = displayManager ?: (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        dm.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(m)
        return Size(m.widthPixels.coerceAtLeast(1), m.heightPixels.coerceAtLeast(1))
    }

    private fun rotation(): Int {
        val d = displayManager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return 0
        return d.rotation * 90
    }

    private fun build() {
        val h = harness ?: return
        val now = SystemClock.elapsedRealtimeNanos()
        val decision = h.eventBuffer.onBuild(now)
        var lookAgain: Long? = null
        h.hub.buildStarted()
        try {
            @Suppress("DEPRECATION")
            displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(metrics)
            val w = metrics.widthPixels.coerceAtLeast(1)
            val hgt = metrics.heightPixels.coerceAtLeast(1)
            val walk = NodeWalker.walk(this, w, hgt)
            // An app window without content yet, and maybe no event to say when it has some.
            lookAgain = relook.after(walk.incomplete)
            if (lookAgain != null && relook.attempt == 1 && walk.pkg != packageName) {
                h.timeline.add("state", "an app window has no content yet (${walk.pkg.ifEmpty { "?" }}); looking again")
            }
            val snap = Snapshot(
                windows = walk.windows,
                pkg = walk.pkg,
                activity = activityByPkg[walk.pkg].orEmpty(),
                screenW = w,
                screenH = hgt,
                rotation = rotation(),
                imeVisible = walk.imeVisible,
                recentWebViewChange = LoadingHeuristics.recentWebViewChange(
                    walk.hasWebView, h.eventBuffer.lastContentChangeNs, now,
                ),
            )
            val tEvent = if (decision.tEventNs != 0L) decision.tEventNs else now
            // An app window that is listed but cannot be read yet is an app on its way up, not a
            // screen at rest: for the first looks (1.75 s in all) such a state is not called stable.
            // After that the screen is taken for what it is: some apps never show any content.
            val comingUp = lookAgain != null && relook.attempt <= UNSETTLED_LOOKS
            val built = builder.build(snap, h.hub.nextSeq(), decision.stable && !comingUp, tEvent) {
                SystemClock.elapsedRealtimeNanos()
            }
            val sent = h.hub.publish(built, lookAgain != null)
            // Drawings follow their elements, and the bar learns where the keyboard is.
            h.overlay.onState(built.state)
            // No entry for our own screens: the main screen shows the timeline, so logging its
            // states would change the screen, which would build another state, and so on.
            if (sent != StateHub.Sent.NONE && built.state.pkg != packageName) {
                val s = built.state
                val buildMs = (s.tReadyNs - now) / 1_000_000
                h.timeline.add(
                    s.tReadyNs, "state",
                    "#${s.seq} ${if (sent == StateHub.Sent.FULL) "full" else "diff"} n=${s.n} " +
                        "${if (s.stable) "stable" else "moving"} walk+build ${buildMs}ms",
                )
            }
            ReactBench.onState(built.state, h)
        } catch (e: Exception) {
            h.hub.buildEnded()
            h.timeline.add("state", "build failed: ${e.javaClass.simpleName}")
        }
        // The buffer's own re-arm is sooner than any second look; an event that arrives first
        // replaces either (onAccessibilityEvent removes and posts again).
        val rearm = decision.rearmMs ?: lookAgain
        if (rearm != null) {
            val handler = buildHandler ?: return
            handler.removeCallbacks(buildRunnable)
            handler.postDelayed(buildRunnable, rearm)
        }
    }

    private fun trackActivity(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString() ?: return
        if (isActivity(pkg, cls)) activityByPkg[pkg] = cls
        if (activityByPkg.size > 64) activityByPkg.clear()
    }

    /** Dialogs and popups also fire WINDOW_STATE_CHANGED; only real activities name a screen. */
    private fun isActivity(pkg: String, cls: String): Boolean {
        val key = "$pkg/$cls"
        isActivityCache[key]?.let { return it }
        val result = try {
            packageManager.getActivityInfo(ComponentName(pkg, cls), 0)
            true
        } catch (e: Exception) {
            looksLikeActivity(cls)
        }
        if (isActivityCache.size > 256) isActivityCache.clear()
        isActivityCache[key] = result
        return result
    }

    companion object {
        /** For this many second looks in a row a screen with an unreadable app window is not called stable. */
        const val UNSETTLED_LOOKS = 3

        fun kindOf(eventType: Int): UiEvent = when (eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> UiEvent.CLICKED
            AccessibilityEvent.TYPE_VIEW_LONG_CLICKED -> UiEvent.LONG_CLICKED
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> UiEvent.SCROLLED
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> UiEvent.TEXT_CHANGED
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> UiEvent.WINDOW_STATE
            else -> UiEvent.OTHER
        }

        /** Fallback when the package manager cannot tell (package not visible to us). */
        fun looksLikeActivity(cls: String): Boolean =
            !cls.startsWith("android.widget.") && !cls.startsWith("android.view.") &&
                !cls.endsWith("Dialog") && !cls.contains("PopupWindow") && !cls.contains("Toast") &&
                !cls.contains("$") && cls.contains('.')
    }
}
