package dev.zenithblue.freefall.overlay

import android.accessibilityservice.AccessibilityService
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.database.ContentObserver
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings as SystemSettings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.view.accessibility.AccessibilityWindowInfo
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import dev.zenithblue.freefall.BuildConfig
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.R
import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.arbiter.TouchArbiter
import dev.zenithblue.freefall.safety.AskCoordinator
import dev.zenithblue.freefall.safety.ConfirmCoordinator
import dev.zenithblue.freefall.safety.SheetDesk
import dev.zenithblue.freefall.state.RawNode
import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.ScreenStateBuilder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

/**
 * The agent's on-screen presence (docs/08), all in TYPE_ACCESSIBILITY_OVERLAY windows owned by
 * the accessibility service:
 *  - a full-screen canvas that can never be touched: the finger, the drawings, outlines;
 *  - the command bar, the only large thing that takes touches: a small pill that grows into a
 *    panel and back, and moves between its places on the screen (see [applyBarLayout]);
 *  - a 24 dp close button for every drawing;
 *  - a 1×1 px window that hears every touch outside itself, so a user touch pauses the agent;
 *  - the review sheet, shown only while a risky action waits for approval.
 * Every public method may be called from any thread.
 */
class OverlayController(
    private val service: AccessibilityService,
    private val h: Harness,
) : ConfirmCoordinator.Ui, AskCoordinator.Ui, CommandBarView.Listener {
    private val main = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val imm = service.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    private val density = service.resources.displayMetrics.density
    private val micStub = MicStub()
    private val model = BarModel()

    private var palette = Palette(service, "system", 92)
    private var canvas: OverlayView? = null
    private var bar: CommandBarView? = null
    private var barParams: WindowManager.LayoutParams? = null

    /** True from the moment the bar's window exists; its place can be changed from then on. */
    private var barAdded = false

    /**
     * Where the bar's panel is on the screen right now, also in the middle of a movement.
     * Null before the bar is up and while its window is stretched over the app for typing.
     */
    private var shownBox: Box? = null

    /** The movement of the panel from one shape or place to another, while one runs, and where it ends. */
    private var morph: ValueAnimator? = null
    private var morphTo: Box? = null

    /** The widest the collapsed pill has been since the agent began to work (see [BarMotion.pillWidth]). */
    private var pillFloor = 0

    /** Set before a render whose change of shape must not take time, because a touch waits behind it. */
    private var snapNext = false
    private var watcher: View? = null
    private var sheet: View? = null
    private val closeButtons = HashMap<String, View>()

    // ---- what the bar shows --------------------------------------------------------------
    private var agent = AgentState.RUNNING
    private var expanded = false
    private var listening = false
    private var menu = false
    private var working = false
    private var notice = ""
    private var countdown = 0
    private var dragging = false
    private var dragX = 0
    private var dragY = 0
    private var snap = "top_center"
    private var replySp = 14
    private var keepExpanded = "auto"

    /** True while the bar's text field has the keyboard. Read by the service's key filter. */
    @Volatile
    var typing = false
        private set

    /** Top of the keyboard in screen pixels while it is open for our field, else -1. */
    private var imeTop = -1
    private var imePolls = 0
    private var imeMissing = 0

    /** did -> the screen (package/activity) its target belongs to. */
    private val drawingScreens = HashMap<String, String>()

    /** True while the bar's window covers the app above the keyboard (see [CommandBarView]). */
    private var shielding = false

    @Volatile
    private var speed = Speed.BALANCED

    @Volatile
    private var animationScale = 1f

    // ---- drawings --------------------------------------------------------------------------
    private val drawings = LinkedHashMap<String, DrawItem>()
    private var lastState: ScreenState? = null

    /** Time of the last touch that landed on one of our own windows. */
    @Volatile
    private var lastOwnTouchNs = 0L

    @Volatile
    var status: String = "not attached"
        private set

    private val stopWorking = Runnable {
        working = false
        model.doing = ""
        render()
    }
    private val clearNotice = Runnable {
        notice = ""
        render()
    }
    private val closeMenu = Runnable {
        menu = false
        render()
    }
    private val autoResume = object : Runnable {
        override fun run() {
            if (agent != AgentState.PAUSED_BY_USER || !h.settings.autoResume) {
                setCountdown(0)
                return
            }
            val idleMs = (SystemClock.elapsedRealtimeNanos() - h.arbiter.lastUserActivity) / 1_000_000
            val over = idleMs - h.arbiter.resumeIdleMs
            if (over < 0) {
                setCountdown(0)
            } else if (over >= AUTO_RESUME_COUNT_MS) {
                setCountdown(0)
                h.arbiter.resumeByUser()
                return
            } else {
                setCountdown(((AUTO_RESUME_COUNT_MS - over + 999) / 1000).toInt())
            }
            main.postDelayed(this, 200)
        }
    }

    // ---- attach / detach ---------------------------------------------------------------

    fun attach() = main.post {
        if (canvas != null) return@post
        try {
            readSettings()
            val c = OverlayView(service)
            c.setPalette(palette)
            c.animationScale = animationScale
            wm.addView(c, canvasParams())
            canvas = c
            track(c)

            val b = CommandBarView(service, palette, micStub, this)
            b.animated = animationScale > 0f
            val p = barBaseParams()
            barParams = p
            bar = b
            shownBox = null
            // What it shows decides how large it is, so that comes first.
            render()
            if (animationScale > 0f) b.alpha = 0f
            wm.addView(b, p)
            barAdded = true
            track(b)
            main.post { dropIn() }

            val w = View(service).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                setOnTouchListener { _, e ->
                    if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) onOutsideTouch(e.eventTime)
                    false
                }
            }
            wm.addView(w, watcherParams())
            watcher = w
            track(w)
            status = "attached"
            // "Remove animations" in the system settings takes effect at once (docs/08 §9).
            try {
                service.contentResolver.registerContentObserver(
                    SystemSettings.Global.getUriFor(SystemSettings.Global.ANIMATOR_DURATION_SCALE), false, animationObserver,
                )
            } catch (e: Exception) {
                // The value read at attach stays in use.
            }
            render()
        } catch (e: Exception) {
            status = "failed: ${e.javaClass.simpleName}"
            h.timeline.add("overlay", "attach failed: ${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}")
        }
    }

    private val animationObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            applySettings()
        }
    }

    fun detach() = main.post {
        main.removeCallbacksAndMessages(null)
        stopMorph()
        barAdded = false
        shownBox = null
        pillFloor = 0
        try {
            service.contentResolver.unregisterContentObserver(animationObserver)
        } catch (e: Exception) {
            // not registered
        }
        val all = ArrayList<View?>(listOf(canvas, bar, watcher, sheet))
        all.addAll(closeButtons.values)
        for (v in all) {
            if (v != null) {
                untrack(v)
                try {
                    wm.removeViewImmediate(v)
                } catch (e: Exception) {
                    // not attached
                }
            }
        }
        closeButtons.clear()
        drawings.clear()
        canvas = null
        bar = null
        barParams = null
        watcher = null
        sheet = null
        desk.clear()
        typing = false
        shielding = false
        imeTop = -1
        expanded = false
        status = "not attached"
    }

    /** Colours, sizes and speeds changed in Settings, or the phone switched between light and dark. */
    fun applySettings() = main.post {
        readSettings()
        canvas?.setPalette(palette)
        canvas?.animationScale = animationScale
        bar?.applyPalette(palette)
        bar?.animated = animationScale > 0f
        applyBarLayout()
        render()
    }

    private fun readSettings() {
        val s = h.settings
        palette = Palette(service, s.accent, s.barOpacity)
        speed = Speed.of(s.actionSpeed)
        snap = s.barPosition
        replySp = s.replyTextSp
        keepExpanded = s.keepExpanded
        animationScale = try {
            SystemSettings.Global.getFloat(service.contentResolver, SystemSettings.Global.ANIMATOR_DURATION_SCALE, 1f)
        } catch (e: Exception) {
            1f
        }
    }

    // ---- what the agent and the controller tell the bar ----------------------------------

    fun setState(s: AgentState) = main.post {
        agent = s
        canvas?.setTakenOver(s == AgentState.PAUSED_BY_USER)
        if (s != AgentState.RUNNING) {
            working = false
            main.removeCallbacks(stopWorking)
        }
        main.removeCallbacks(autoResume)
        countdown = 0
        if (s == AgentState.PAUSED_BY_USER && h.settings.autoResume) main.postDelayed(autoResume, 200)
        render()
    }

    /** An action finished: the agent is at work for a moment longer. */
    fun setLatency(@Suppress("UNUSED_PARAMETER") ms: Long) = main.post {
        main.removeCallbacks(stopWorking)
        main.postDelayed(stopWorking, WORKING_LINGER_MS)
    }

    /** `say{text,stream}`: the reply on the bar. */
    fun say(text: String, stream: Boolean = false) = main.post {
        model.onSay(text, stream)
        render()
    }

    fun status(text: String) = main.post {
        model.onStatus(text)
        render()
    }

    /** A short notice (usage, for example) that goes away by itself and never stops the task. */
    fun notice(text: String, ms: Int) = main.post {
        notice = BarModel.clip(text, 120)
        main.removeCallbacks(clearNotice)
        main.postDelayed(clearNotice, ms.toLong())
        render()
    }

    /** Where the finger rests after an action. */
    fun pointer(xPx: Float, yPx: Float) = main.post { canvas?.settle(xPx, yPx) }

    /**
     * The dispatcher is about to run [action] on [target]: show the finger doing it.
     * Returns how long the dispatcher should hold the action back so the finger arrives first,
     * which is 0 except at the Deliberate speed (docs/08 §3). Never blocks.
     */
    fun onAction(action: Action, target: RawNode?, screenW: Int, screenH: Int): Long {
        val effect = FingerPlan.effect(action, target, screenW, screenH)
        val s = speed
        if (effect == FingerEffect.None && !action.touchesDevice) return 0L
        main.post {
            working = true
            main.removeCallbacks(stopWorking)
            main.postDelayed(stopWorking, WORKING_MAX_MS)
            model.doing = BarModel.describe(effect)
            if (keepExpanded == "always" && !expanded) expanded = true
            if (keepExpanded == "never" && expanded && !typing) expanded = false
            val icon = (effect as? FingerEffect.OpenApp)?.let { appIcon(it.pkg) }
            canvas?.chipTop = barBottom().toFloat()
            canvas?.play(effect, s.moveMs, icon)
            // Debug builds say what the finger shows; nothing of it is in the accessibility tree.
            if (BuildConfig.DEBUG && effect != FingerEffect.None) {
                Log.i(Harness.LOG_TAG, "finger: ${effect.javaClass.simpleName} for ${action.name}, speed ${s.wire}")
            }
            render()
        }
        // With animations switched off nothing travels, so there is nothing to wait for.
        return if (effect == FingerEffect.None) 0L else (s.waitMs * animationScale.coerceIn(0f, 1f)).toLong()
    }

    fun highlight(r: Rect, ms: Long) = main.post {
        canvas?.showHighlight(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), ms)
    }

    /** The QS tile or the app asked for the bar. [tRequestNs] is when, for the log. */
    fun expand(tRequestNs: Long = 0L) = main.post {
        expanded = true
        menu = false
        render()
        if (tRequestNs != 0L) {
            val ms = (SystemClock.elapsedRealtimeNanos() - tRequestNs) / 1_000_000
            h.timeline.add("overlay", "bar: expanded ${ms} ms after the tile")
        }
    }

    val isExpanded: Boolean get() = expanded

    /**
     * Takes everything we draw off the screen for the frame a capture reads, so a screenshot
     * shows the app and not the agent (docs/08 §3). Blocks the calling thread for two frames.
     */
    fun <T> hiddenForCapture(capture: () -> T): T {
        val hidden = CountDownLatch(1)
        main.post {
            canvas?.alpha = 0f
            bar?.alpha = 0f
            for (v in closeButtons.values) v.alpha = 0f
            main.postDelayed({ hidden.countDown() }, CAPTURE_HIDE_MS)
        }
        hidden.await(300, TimeUnit.MILLISECONDS)
        try {
            return capture()
        } finally {
            main.post {
                canvas?.alpha = 1f
                bar?.alpha = 1f
                for (v in closeButtons.values) v.alpha = 1f
            }
        }
    }

    // ---- drawings (docs/08 §4) -----------------------------------------------------------

    fun draw(items: List<DrawItem>) = main.post {
        for (item in items) {
            drawings[item.did] = item
            // Element ids are per screen (StableIdGen): "e9" of Settings is not "e9" of the
            // launcher. A drawing belongs to the screen that was up when it was drawn.
            if (item.target != null) drawingScreens[item.did] = screenKey(lastState) else drawingScreens.remove(item.did)
            main.removeCallbacksAndMessages(item.did)
            if (item.ms > 0) main.postAtTime({ gone(item.did, "expired") }, item.did, SystemClock.uptimeMillis() + item.ms)
        }
        placeDrawings(reportGone = true)
    }

    /** [dids] = null clears everything. The controller asked, so nothing is reported back. */
    fun clear(dids: List<String>?) = main.post {
        val ids = dids ?: drawings.keys.toList()
        for (did in ids) removeDrawing(did)
    }

    /** A new state was built: drawings follow their elements, and the keyboard may have moved. */
    fun onState(state: ScreenState) {
        main.post {
            lastState = state
            if (drawings.isNotEmpty()) placeDrawings(reportGone = state.stable)
            val ime = state.nodes.firstOrNull { it.role == "ime" }
            if (typing && ime != null) onImeTop(ime.y1 * screenH() / 1000)
        }
    }

    private fun placeDrawings(reportGone: Boolean) {
        val c = canvas ?: return
        val state = lastState
        val nodes = state?.nodes?.associateBy { it.id } ?: emptyMap()
        val here = screenKey(state)
        val w = screenW()
        val hgt = screenH()
        val placed = ArrayList<Placed>(drawings.size)
        val lost = ArrayList<String>()
        for (item in drawings.values) {
            val sameScreen = drawingScreens[item.did].let { it == null || it == here }
            val p = Drawings.place(item, { id -> if (sameScreen) nodes[id]?.let { intArrayOf(it.x1, it.y1, it.x2, it.y2) } else null }, w, hgt, density)
            if (p != null) {
                placed.add(p)
            } else if (reportGone && state != null) {
                lost.add(item.did)
            }
        }
        c.setDrawings(placed)
        for (p in placed) placeCloseButton(p)
        for (did in lost) gone(did, "target_removed")
    }

    private fun gone(did: String, why: String) {
        if (drawings.containsKey(did)) {
            removeDrawing(did)
            h.router.broadcast(dev.zenithblue.freefall.net.Protocol.drawGone(did, why))
            h.timeline.add("overlay", "drawing $did gone: $why")
        }
    }

    private fun screenKey(state: ScreenState?): String = if (state == null) "" else state.pkg + "/" + state.act

    private fun removeDrawing(did: String) {
        drawings.remove(did)
        drawingScreens.remove(did)
        main.removeCallbacksAndMessages(did)
        canvas?.removeDrawing(did)
        closeButtons.remove(did)?.let { v ->
            untrack(v)
            try {
                wm.removeViewImmediate(v)
            } catch (e: Exception) {
                // already gone
            }
        }
    }

    /** The X at the drawing's upper-left corner: the only part of a drawing that takes a touch. */
    private fun placeCloseButton(p: Placed) {
        val size = dp(Drawings.CLOSE_SIZE.toInt())
        val x = (p.closeX - size / 2f).toInt()
        val y = (p.closeY - size / 2f).toInt()
        val existing = closeButtons[p.item.did]
        if (existing != null) {
            val lp = existing.layoutParams as WindowManager.LayoutParams
            if (lp.x != x || lp.y != y) {
                lp.x = x
                lp.y = y
                try {
                    wm.updateViewLayout(existing, lp)
                } catch (e: Exception) {
                    // detached meanwhile
                }
                debugBounds("draw-x: ${p.item.did}", existing)
            }
            return
        }
        val did = p.item.did
        val v = GlyphView(service, GlyphView.Kind.CLOSE, 0xFFFFFFFF.toInt()).apply {
            disc = palette.drawingOutline
            contentDescription = "Remove this drawing"
            setOnTouchListener { _, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) lastOwnTouchNs = SystemClock.elapsedRealtimeNanos()
                false
            }
            setOnClickListener {
                if (drawings.containsKey(did)) {
                    removeDrawing(did)
                    h.router.broadcast(dev.zenithblue.freefall.net.Protocol.drawClosed(did, "user"))
                    h.timeline.add("overlay", "drawing $did closed by the user")
                }
            }
        }
        val lp = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
            title = "Freefall drawing close"
            edgeToEdge(this)
        }
        try {
            wm.addView(v, lp)
            closeButtons[did] = v
            track(v)
            debugBounds("draw-x: $did", v)
        } catch (e: Exception) {
            h.timeline.add("overlay", "close button failed: ${e.javaClass.simpleName}")
        }
    }

    // ---- the bar's buttons (CommandBarView.Listener, main thread) --------------------------

    override fun onOwnTouch() {
        lastOwnTouchNs = SystemClock.elapsedRealtimeNanos()
    }

    override fun onCapsuleTap() {
        if (typing) exitTyping()
        expanded = !expanded
        menu = false
        render()
    }

    override fun onCapsuleLongPress() {
        bar?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        menu = true
        main.removeCallbacks(closeMenu)
        main.postDelayed(closeMenu, MENU_MS)
        render()
    }

    override fun onDrag(dx: Int, dy: Int) {
        val b = bar ?: return
        if (typing) exitTyping()
        if (!dragging) {
            val xy = IntArray(2)
            b.panel.getLocationOnScreen(xy)
            dragX = xy[0]
            dragY = xy[1]
            dragging = true
        }
        dragX = (dragX + dx).coerceIn(0, (screenW() - b.panel.width).coerceAtLeast(0))
        dragY = (dragY + dy).coerceIn(0, (screenH() - b.panel.height).coerceAtLeast(0))
        applyBarLayout()
    }

    override fun onDragEnd() {
        val b = bar ?: return
        // Where the finger let go; the panel glides from there to its place.
        shownBox = shownBox?.copy(left = dragX, top = dragY)
        dragging = false
        // Snap to the nearest of the four places and remember it.
        val centre = dragX + b.panel.width / 2f
        snap = when {
            dragY > screenH() * 0.55f -> "bottom"
            centre < screenW() * 0.36f -> "top_left"
            centre > screenW() * 0.64f -> "top_right"
            else -> "top_center"
        }
        h.settings.barPosition = snap
        applyBarLayout(animate = true)
        logPill()
    }

    override fun onStop() {
        h.stopTask("bar")
    }

    override fun onResume() {
        h.arbiter.resumeByUser()
    }

    override fun onStart() {
        h.arbiter.resumeByUser()
    }

    override fun onFieldTap() {
        if (!typing) enterTyping()
    }

    override fun onSend(text: String) {
        exitTyping()
        model.onUserText()
        h.onUserText(text)
        render()
    }

    override fun onMic() {
        listening = !listening
        h.router.broadcast(
            dev.zenithblue.freefall.net.Protocol.userVoice(if (listening) "start" else "end", SystemClock.elapsedRealtimeNanos())
        )
        h.timeline.add("overlay", if (listening) "microphone on (stub: nothing is recorded)" else "microphone off")
        render()
    }

    override fun onClose() {
        h.closeSession("bar")
    }

    override fun onSettings() {
        menu = false
        render()
        h.openSettings()
    }

    override fun onCopyReply(text: String) {
        if (text.isBlank()) return
        try {
            val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Freefall", text))
            bar?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            notice("Copied", 1500)
        } catch (e: Exception) {
            // The clipboard is not available to background windows on some versions.
        }
    }

    /** While typing, a finger came down on the app above the keyboard: the user takes over. */
    override fun onOutsideDown() {
        h.arbiter.onUserTouch(SystemClock.elapsedRealtimeNanos())
    }

    override fun onOutsideUp(x: Float, y: Float, tap: Boolean) {
        exitTyping()
        expanded = false
        // At once: the tap that is handed on below must not find the bar's window still in its way.
        snapNext = true
        render()
        if (tap) {
            // Our window swallowed that tap. Hand it on to the app once the window is small again.
            main.postDelayed({
                replayTap(x, y)
            }, REPLAY_DELAY_MS)
        }
    }

    private fun replayTap(x: Float, y: Float) {
        try {
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x, y)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 50L))
                .build()
            service.dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            // The user can tap again.
        }
    }

    // ---- typing in an overlay (docs/08 §2) -------------------------------------------------

    private fun enterTyping() {
        val b = bar ?: return
        typing = true
        imeTop = -1
        shielding = false
        expanded = true
        applyBarLayout()
        b.field.requestFocus()
        showIme(b)
        imePolls = 0
        imeMissing = 0
        main.removeCallbacks(imeWatch)
        main.postDelayed(imeWatch, IME_POLL_MS)
        render()
    }

    private fun showIme(b: CommandBarView) {
        if (Build.VERSION.SDK_INT >= 30) b.field.windowInsetsController?.show(WindowInsets.Type.ime())
        // Not SHOW_IMPLICIT: the keyboard may refuse an implicit request, and the user did tap the field.
        imm.showSoftInput(b.field, 0)
    }

    /**
     * Where the keyboard is, while the bar's field has it. The bar's window is small and sits at
     * the top, so it gets no keyboard inset; the window list says where the keyboard is instead.
     * The same look notices when the keyboard has gone (back key), which ends typing.
     */
    private val imeWatch = object : Runnable {
        override fun run() {
            val b = bar
            if (!typing || b == null) return
            imePolls++
            val top = keyboardTop()
            if (top > 0) {
                imeMissing = 0
                onImeTop(top)
            } else if (shielding) {
                if (++imeMissing >= IME_GONE_POLLS) {
                    exitTyping()
                    render()
                    return
                }
            } else if (imePolls <= IME_ASK_POLLS && imePolls % 3 == 0) {
                // The window may not have had focus yet when the keyboard was first asked for.
                showIme(b)
            }
            main.postDelayed(this, IME_POLL_MS)
        }
    }

    /** The top edge of the on-screen keyboard in pixels, or -1 when none is up. */
    private fun keyboardTop(): Int {
        try {
            val ime = service.windows?.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return -1
            val r = Rect()
            ime.getBoundsInScreen(r)
            val h = screenH()
            if (r.height() <= 0) return -1
            if (r.top > h / 5) return r.top
            // A keyboard window can be as large as the screen: its keys say where it really is.
            val root = ime.root ?: return -1
            var top = Int.MAX_VALUE
            var visited = 0
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            while (stack.isNotEmpty() && visited < 400) {
                val n = stack.removeLast()
                visited++
                if (!n.isVisibleToUser) continue
                if (n.childCount == 0) {
                    n.getBoundsInScreen(r)
                    if (r.height() > 0 && r.top > h / 5 && r.top < top) top = r.top
                } else {
                    for (i in 0 until n.childCount) n.getChild(i)?.let { stack.addLast(it) }
                }
            }
            return if (top == Int.MAX_VALUE) -1 else top
        } catch (e: Exception) {
            return -1
        }
    }

    private fun exitTyping() {
        val b = bar ?: return
        if (!typing) return
        typing = false
        imeTop = -1
        shielding = false
        main.removeCallbacks(imeWatch)
        try {
            imm.hideSoftInputFromWindow(b.field.windowToken, 0)
        } catch (e: Exception) {
            // no token yet
        }
        b.field.clearFocus()
        applyBarLayout()
        logPill()
    }

    private fun onImeTop(top: Int) {
        if (!typing || top <= 0 || top >= screenH()) return
        if (top == imeTop && shielding) return
        imeTop = top
        shielding = true
        applyBarLayout()
        logPill()
    }

    // ---- touches -----------------------------------------------------------------------

    /**
     * ACTION_OUTSIDE arrives for every touch that starts outside the 1×1 watcher, also for
     * touches on our own windows. Those report themselves through [lastOwnTouchNs], but the two
     * events can arrive in either order, so decide a moment later.
     *
     * Two times are in play. Whether one of our own windows claimed the touch is a matter of
     * when the two events arrived here. Whether it was one of the agent's own taps is a matter
     * of when the touch was made ([eventTimeMs]): a busy main thread hears about it late.
     */
    private fun onOutsideTouch(eventTimeMs: Long) {
        val arrived = SystemClock.elapsedRealtimeNanos()
        val t = TouchArbiter.touchTimeNs(arrived, SystemClock.uptimeMillis(), eventTimeMs)
        main.postDelayed({
            val own = lastOwnTouchNs
            if (own != 0L && abs(own - arrived) <= OWN_TOUCH_WINDOW_NS) return@postDelayed
            // The agent's own taps reach the watcher too. They are not the user: the bar stays as it is.
            if (h.arbiter.isOwnTouch(t)) return@postDelayed
            if (typing) {
                // With the keyboard up, the app is behind our own window, so a touch we only
                // hear about here landed on the keyboard: the user is typing to us.
                if (shielding) return@postDelayed
                exitTyping()
            }
            if (expanded && keepExpanded != "always") {
                expanded = false
                menu = false
                // At once: the user is on the app now, and the next touch there must reach it.
                snapNext = true
                render()
            }
            h.arbiter.onUserTouch(t)
        }, OWN_TOUCH_DELAY_MS)
    }

    // ---- rendering ---------------------------------------------------------------------

    private fun setCountdown(n: Int) {
        if (countdown != n) {
            countdown = n
            render()
        }
    }

    private fun render() {
        val b = bar ?: return
        b.render(
            BarState(
                agent = agent,
                expanded = expanded,
                typing = typing,
                listening = listening,
                working = working,
                menu = menu,
                statusLine = model.statusLine(agent, working, listening, countdown),
                reply = model.reply,
                notice = notice,
                replySp = replySp,
            )
        )
        b.animateRows(applyBarLayout(animate = true))
        h.onBarStatus(model.statusLine(agent, working, listening, countdown))
        logPill()
    }

    private var loggedPill = ""

    /**
     * Debug builds only: where the bar and its buttons are on screen, once they have been laid
     * out. tools/device_test.py finds them through these lines.
     */
    private fun logPill() {
        if (!BuildConfig.DEBUG) return
        main.removeCallbacksAndMessages(PILL_TOKEN)
        main.postAtTime({
            val b = bar ?: return@postAtTime
            // While the panel moves its boxes are on their way; the end of the movement logs them.
            if (morph != null) return@postAtTime
            val word = when (agent) {
                AgentState.RUNNING -> "Running"
                AgentState.PAUSED_BY_USER -> "Paused"
                AgentState.STOPPED -> "Stopped"
            }
            val sb = StringBuilder("pill: ").append(word)
            sb.append(if (expanded) " expanded" else " collapsed")
            if (typing) sb.append(if (shielding) " typing shield" else " typing")
            if (listening) sb.append(" listening")
            if (working) sb.append(" working")
            if (menu) sb.append(" menu")
            if (notice.isNotEmpty()) sb.append(" notice")
            box(sb, "", b.panel)
            box(sb, " capsule", b.capsule)
            if (agent == AgentState.RUNNING) box(sb, " stop", b.stopButton)
            if (agent == AgentState.PAUSED_BY_USER) {
                box(sb, " resume", b.resumeButton)
                box(sb, " pstop", b.pausedStopButton)
            }
            if (agent == AgentState.STOPPED) box(sb, " start", b.startButton)
            if (expanded) {
                box(sb, " field", b.field)
                box(sb, " send", b.sendButton)
                box(sb, " mic", b.micButton)
            }
            if (menu) {
                box(sb, " close", b.closeButton)
                box(sb, " settings", b.settingsButton)
            }
            val line = sb.toString()
            if (line != loggedPill) {
                loggedPill = line
                Log.i(Harness.LOG_TAG, line)
            }
        }, PILL_TOKEN, SystemClock.uptimeMillis() + DEBUG_BOUNDS_DELAY_MS)
    }

    private fun box(sb: StringBuilder, name: String, v: View) {
        if (!v.isAttachedToWindow || !v.isShown) return
        val xy = IntArray(2)
        v.getLocationOnScreen(xy)
        sb.append(name).append(" [").append(xy[0]).append(',').append(xy[1]).append(',')
            .append(xy[0] + v.width).append(',').append(xy[1] + v.height).append(']')
    }

    private fun debugBounds(label: String, vararg views: View) {
        if (!BuildConfig.DEBUG) return
        main.postDelayed({
            val sb = StringBuilder(label)
            for (v in views) {
                if (!v.isAttachedToWindow) return@postDelayed
                box(sb, "", v)
            }
            Log.i(Harness.LOG_TAG, sb.toString())
        }, DEBUG_BOUNDS_DELAY_MS)
    }

    // ---- the review sheet (docs/08 §6; the logic is ConfirmCoordinator's, unchanged) ---------

    /** Which of the two sheets is up; a tap goes to that one only (see [SheetDesk]). */
    private val desk = SheetDesk(
        supersedeQuestion = { h.ask.supersede() },
        answerQuestion = { allow -> h.ask.onUser(allow) },
        answerReview = { allow -> h.confirm.onUser(allow) },
    )

    override fun show(reason: String, text: String, countdownMs: Long) = showSheet(
        kind = SheetDesk.Kind.REVIEW,
        title = "Press “${text.take(60)}”?",
        why = "Freefall asks first because this looks like “$reason”. Nothing happens unless you say so.",
        description = "Freefall asks before a risky action",
        countdownMs = countdownMs,
        target = text,
    )

    /** A question from the planner (`ask`, docs/04): the same sheet, with the planner's words. */
    override fun showQuestion(text: String, countdownMs: Long) = showSheet(
        kind = SheetDesk.Kind.QUESTION,
        title = text.take(AskCoordinator.MAX_TEXT),
        why = "The planner asks before it goes on. Nothing happens unless you say so.",
        description = "Freefall's planner asks a question",
        countdownMs = countdownMs,
        target = null,
    )

    /** The question's time is over. A review sheet that took its place stays where it is. */
    override fun hideQuestion() {
        main.post { if (desk.hides(SheetDesk.Kind.QUESTION)) removeSheet() }
    }

    private fun showSheet(kind: SheetDesk.Kind, title: String, why: String, description: String, countdownMs: Long, target: String?) {
        main.post {
            // A review takes a question's place (the question is answered "busy"); a question
            // never takes a review's.
            if (!desk.shows(kind)) return@post
            removeSheet()
            // Adding a window fires window events; they are ours, not the user's.
            h.arbiter.markSelf(500)
            val p = palette
            val titleView = TextView(service).apply {
                setTextColor(p.onSurface)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                text = title
            }
            val whyView = TextView(service).apply {
                setTextColor(p.onSurfaceDim)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                text = why
                setPadding(0, dp(4), 0, 0)
            }
            val texts = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                addView(titleView)
                addView(whyView)
            }
            val ring = CountdownRingView(service, p.accent, p.surfaceHigh, p.onSurface)
            val top = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(ring, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(14) })
                addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            val cancel = sheetButton(service.getString(R.string.confirm_cancel), filled = false).apply {
                setOnClickListener { desk.answer(kind, false) }
            }
            val allow = sheetButton(service.getString(R.string.confirm_allow), filled = true).apply {
                setOnClickListener { desk.answer(kind, true) }
            }
            val buttons = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(16), 0, 0)
                addView(cancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)))
                addView(allow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { marginStart = dp(10) })
            }
            val root = object : LinearLayout(service) {
                override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN) lastOwnTouchNs = SystemClock.elapsedRealtimeNanos()
                    return super.dispatchTouchEvent(ev)
                }
            }.apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    val r = 28f * density
                    cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                    setColor(p.surface or 0xFF000000.toInt())
                    setStroke(dp(1), p.outline)
                }
                setPadding(dp(20), dp(20), dp(20), dp(24))
                contentDescription = description
                addView(top)
                addView(buttons)
            }
            try {
                wm.addView(root, sheetParams())
                sheet = root
                track(root)
                // A tick when the sheet comes up and another when one second is left.
                root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                var ticked = false
                ring.onTick = { left ->
                    if (!ticked && left in 1..1000) {
                        ticked = true
                        root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
                ring.start(countdownMs)
                canvas?.showReview(target?.let { targetBox(it) })
                debugBounds("sheet: cancel, allow", cancel, allow)
            } catch (e: Exception) {
                desk.hides(kind)
                h.timeline.add("overlay", "confirm sheet failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** The review's time is over. A sheet that is not the review's is left alone. */
    override fun hide() {
        main.post { if (desk.hides(SheetDesk.Kind.REVIEW)) removeSheet() }
    }

    private fun removeSheet() {
        canvas?.showReview(null)
        val s = sheet ?: return
        h.arbiter.markSelf(500)
        untrack(s)
        try {
            wm.removeViewImmediate(s)
        } catch (e: Exception) {
            // already gone
        }
        sheet = null
    }

    private fun sheetButton(label: String, filled: Boolean): TextView = TextView(service).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        gravity = Gravity.CENTER
        setPadding(dp(22), 0, dp(22), 0)
        minWidth = dp(96)
        isClickable = true
        setTextColor(if (filled) palette.onAccent else palette.onSurface)
        background = GradientDrawable().apply {
            cornerRadius = 22f * density
            if (filled) setColor(palette.accent) else {
                setColor(palette.surfaceHigh)
                setStroke(dp(1), palette.outline)
            }
        }
    }

    /**
     * The element the sheet is about: the one in the latest state whose label is [text]. The
     * coordinator hands the sheet a label, not an element, and it stays as it is (docs/08 §6).
     */
    private fun targetBox(text: String): RectF? {
        val built = h.hub.latest ?: return null
        for (raw in built.handles.values) {
            if (raw.area > 0 && ScreenStateBuilder.visibleLabel(raw) == text) {
                return RectF(raw.left.toFloat(), raw.top.toFloat(), raw.right.toFloat(), raw.bottom.toFloat())
            }
        }
        return null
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

    // ---- geometry and window params ------------------------------------------------------

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    private fun screenW(): Int = h.service.displaySize().width

    private fun screenH(): Int = h.service.displaySize().height

    private fun systemDimen(name: String, fallbackDp: Int): Int {
        val id = service.resources.getIdentifier(name, "dimen", "android")
        return if (id != 0) service.resources.getDimensionPixelSize(id) else dp(fallbackDp)
    }

    private fun panelWidth(): Int = min((screenW() * 0.92f).toInt(), dp(480))

    private fun barBottom(): Int {
        val b = bar ?: return 0
        if (!b.panel.isAttachedToWindow) return 0
        val xy = IntArray(2)
        b.panel.getLocationOnScreen(xy)
        // A bar at the bottom leaves the top of the screen free for the app chip.
        return if (xy[1] > screenH() / 2) systemDimen("status_bar_height", 24) else xy[1] + b.panel.height
    }

    /** Makes a window use the whole screen as its coordinate space, under the system bars too. */
    private fun edgeToEdge(p: WindowManager.LayoutParams) {
        p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        if (Build.VERSION.SDK_INT >= 30) p.fitInsetsTypes = 0
    }

    private fun barBaseParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        0,
        PixelFormat.TRANSLUCENT,
    ).apply {
        title = "Freefall bar"
        edgeToEdge(this)
    }

    /**
     * Sizes and places the bar's window for what it is doing:
     *  - at rest it is exactly as large as the panel and its halo, never focusable: a small
     *    pill when collapsed, the full panel when expanded;
     *  - with [animate], a change of shape or place is a movement: the window becomes as large
     *    as both shapes together, the panel travels inside it, and at the end the window is
     *    exact again. No window is resized frame by frame;
     *  - while the user types it is focusable, so the keyboard serves our field;
     *  - once the keyboard is up it also covers the app above the keyboard, so that a touch
     *    there is seen as the user taking over and a touch on the keyboard is not.
     * Returns true when a movement was started.
     */
    private fun applyBarLayout(animate: Boolean = false): Boolean {
        val p = barParams ?: return false
        val b = bar ?: return false
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!typing) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val soft = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
            (if (typing) WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE else WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED)
        val flagsChanged = p.flags != flags || p.softInputMode != soft
        p.flags = flags
        p.softInputMode = soft
        val quick = snapNext
        snapNext = false
        if (typing && shielding && imeTop > 0) {
            stopMorph()
            val w = panelWidth()
            p.gravity = Gravity.TOP or Gravity.START
            p.x = 0
            p.y = 0
            p.width = screenW()
            p.height = imeTop
            b.placePanel(w, BarMotion.left(snap, screenW(), w, dp(8), dp(16)), systemDimen("status_bar_height", 24) + dp(4), snap == "bottom", dp(8))
            b.setShield(true)
            shownBox = null
            pillFloor = 0
            updateBar(b, p)
            return false
        }
        val to = targetBox(b)
        val from = shownBox
        if (animate && !quick && animationScale > 0f && from != null && barAdded && !dragging && !typing) {
            if (morph != null && morphTo == to && !flagsChanged) return false   // already on its way there
            if (morph == null && from == to) {
                if (flagsChanged) updateBar(b, p)
                return false
            }
            startMorph(b, p, from, to, drop = false)
            return true
        }
        if (morph == null && from == to && !flagsChanged) return false
        stopMorph()
        settle(b, p, to)
        return false
    }

    /** Where the panel belongs for what the bar shows now, and how large it is there. */
    private fun targetBox(b: CommandBarView): Box {
        val full = panelWidth()
        val wide = expanded || typing
        var (w, height) = b.measurePanel(full, exact = wide)
        if (wide) {
            pillFloor = 0
        } else {
            val atWork = working && agent == AgentState.RUNNING
            val want = BarMotion.pillWidth(w, dp(MIN_PILL_DP), full, if (atWork) pillFloor else 0)
            if (want != w) {
                w = want
                height = b.measurePanel(w, exact = true).second
            }
            pillFloor = if (atWork) w else 0
        }
        val left = if (dragging) dragX.coerceIn(0, (screenW() - w).coerceAtLeast(0)) else BarMotion.left(snap, screenW(), w, dp(8), dp(16))
        val top = when {
            dragging -> dragY
            snap == "bottom" -> screenH() - systemDimen("navigation_bar_height", 48) - dp(8) - height
            else -> systemDimen("status_bar_height", 24) + dp(4)
        }
        return Box(left, top, w, height)
    }

    /** At rest at [box]: the window is the panel and its halo. */
    private fun settle(b: CommandBarView, p: WindowManager.LayoutParams, box: Box) {
        p.gravity = Gravity.TOP or Gravity.START
        p.x = box.left - b.halo
        p.y = box.top - b.halo
        p.width = box.width + 2 * b.halo
        p.height = WindowManager.LayoutParams.WRAP_CONTENT
        b.setShield(false)
        b.placeSettled(box.width)
        shownBox = box
        updateBar(b, p)
    }

    /**
     * Moves the panel from [from] to [to]. [drop] is the bar's arrival: it falls into its place
     * and swings a little past it, so the window gets some room on that side.
     */
    private fun startMorph(b: CommandBarView, p: WindowManager.LayoutParams, from: Box, to: Box, drop: Boolean) {
        stopMorph()
        val room = if (drop) dp(DROP_ROOM_DP) else 0
        val upward = drop && from.top > to.top
        val u = from.union(to)
        val wx = u.left - b.halo
        val wy = u.top - b.halo - (if (upward) room else 0)
        p.gravity = Gravity.TOP or Gravity.START
        p.x = wx
        p.y = wy
        p.width = u.width + 2 * b.halo
        p.height = u.height + 2 * b.halo + room
        b.setShield(false)
        b.placeMoving(from.left - wx, from.top - wy, from.width, from.height)
        shownBox = from
        morphTo = to
        updateBar(b, p)
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = if (drop) DROP_MS else BarMotion.durationMs(from, to, density)
        a.interpolator = if (drop) OvershootInterpolator(1.4f) else PathInterpolator(0.2f, 0f, 0f, 1f)
        a.addUpdateListener {
            if (morph === a) {
                val now = from.lerp(to, it.animatedValue as Float)
                shownBox = now
                b.placeMoving(now.left - wx, now.top - wy, now.width, now.height)
            }
        }
        a.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (morph !== a) return
                morph = null
                morphTo = null
                if (bar === b && barAdded) {
                    settle(b, p, to)
                    logPill()
                }
            }
        })
        morph = a
        // Debug builds say that the panel moves; tools/device_test.py looks for this line.
        if (BuildConfig.DEBUG) {
            Log.i(Harness.LOG_TAG, "bar: moving [${from.left},${from.top},${from.right},${from.bottom}] to [${to.left},${to.top},${to.right},${to.bottom}] in ${a.duration} ms")
        }
        a.start()
    }

    private fun stopMorph() {
        val a = morph ?: return
        morph = null
        morphTo = null
        a.cancel()
    }

    /** The bar arrives: it falls into its place from beyond the nearest edge of the screen. */
    private fun dropIn() {
        val b = bar ?: return
        val p = barParams ?: return
        b.alpha = 1f
        val to = shownBox ?: return
        if (animationScale <= 0f || typing || dragging || morph != null) return
        val from = if (to.top > screenH() / 2) to.copy(top = screenH() + b.halo) else to.copy(top = -to.height - b.halo)
        startMorph(b, p, from, to, drop = true)
    }

    private fun updateBar(b: CommandBarView, p: WindowManager.LayoutParams) {
        if (!barAdded) return
        try {
            wm.updateViewLayout(b, p)
        } catch (e: Exception) {
            // detached meanwhile
        }
    }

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
        // Above the keyboard when one is open.
        val ime = lastState?.nodes?.firstOrNull { it.role == "ime" }
        if (ime != null && lastState?.ime == true) y = screenH() - ime.y1 * screenH() / 1000
        title = "Freefall confirm"
    }

    private fun appIcon(pkg: String) = try {
        if (pkg.isEmpty()) null else service.packageManager.getApplicationIcon(pkg)
    } catch (e: Exception) {
        null
    }

    companion object {
        const val OWN_TOUCH_DELAY_MS = 40L
        const val OWN_TOUCH_WINDOW_NS = 150_000_000L
        const val DEBUG_BOUNDS_DELAY_MS = 200L
        const val WORKING_LINGER_MS = 1500L
        const val WORKING_MAX_MS = 8000L
        const val MENU_MS = 5000L
        const val CAPTURE_HIDE_MS = 34L
        /** Until the bar's window is small again; a tap handed on sooner would land on the bar's own window. */
        const val REPLAY_DELAY_MS = 180L
        const val IME_POLL_MS = 120L
        /** Ask for the keyboard again during the first second and a half. */
        const val IME_ASK_POLLS = 12
        /** The keyboard counts as gone after it was missing this many looks in a row. */
        const val IME_GONE_POLLS = 3
        const val AUTO_RESUME_COUNT_MS = 3000L
        /** The collapsed pill is never narrower than this, whatever it says. */
        const val MIN_PILL_DP = 120
        const val DROP_MS = 420L
        const val DROP_ROOM_DP = 12
        private val PILL_TOKEN = Any()
    }
}
