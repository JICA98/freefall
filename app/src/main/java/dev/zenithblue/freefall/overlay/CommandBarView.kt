package dev.zenithblue.freefall.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.zenithblue.freefall.arbiter.AgentState
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin

/** Everything the bar shows at one moment. The controller builds it; the view only renders it. */
data class BarState(
    val agent: AgentState = AgentState.RUNNING,
    val expanded: Boolean = false,
    val typing: Boolean = false,
    val listening: Boolean = false,
    val working: Boolean = false,
    val menu: Boolean = false,
    val statusLine: String = BarModel.READY,
    val reply: String = "",
    val notice: String = "",
    val replySp: Int = 14,
)

/**
 * The command bar (docs/08 §2): one rounded panel of soft glass. Collapsed it is a small pill
 * with Freefall's mark, one line of status and the stop button; expanded it grows a reply, a
 * text field and its buttons. It lives in its own overlay window.
 *
 * The view is the window's whole content. The window is the panel plus a margin of [halo]
 * pixels on every side, where the panel's shadow and its glow are drawn; a touch in that
 * margin is not the panel's. While the panel moves from one shape to another
 * ([placeMoving]) the window is as large as both shapes together, and while the user types
 * it is stretched over the app above the keyboard; in both cases this view tells touches
 * on the panel from touches next to it.
 */
@SuppressLint("ViewConstructor")
class CommandBarView(
    base: Context,
    private var palette: Palette,
    private val mic: MicStub,
    private val listener: Listener,
) : FrameLayout(base) {

    interface Listener {
        /** Any touch on the bar's panel; it is ours, not the user taking over the app below. */
        fun onOwnTouch()
        fun onCapsuleTap()
        fun onCapsuleLongPress()
        fun onDrag(dx: Int, dy: Int)
        fun onDragEnd()
        fun onStop()
        fun onResume()
        fun onStart()
        fun onFieldTap()
        fun onSend(text: String)
        fun onMic()
        fun onClose()
        fun onSettings()
        fun onCopyReply(text: String)

        /** While typing: a touch next to the panel, on the app below. [tap] = it was a plain tap. */
        fun onOutsideDown()
        fun onOutsideUp(x: Float, y: Float, tap: Boolean)
    }

    private val density = resources.displayMetrics.density
    private val themed = ContextThemeWrapper(
        base, if (palette.dark) android.R.style.Theme_DeviceDefault else android.R.style.Theme_DeviceDefault_Light,
    )
    private val slop = ViewConfiguration.get(base).scaledTouchSlop

    /** The margin around the panel inside the window: room for the shadow and the glow. */
    val halo: Int = dp(HALO_DP)

    val panel = LinearLayout(themed)
    val capsule = LinearLayout(themed)
    private val orb = OrbView(themed, palette.accent) { mic.level() }
    private val statusText = TextView(themed)
    val stopButton = GlyphView(themed, GlyphView.Kind.STOP, palette.onSurface)
    private val noticeText = TextView(themed)
    private val replyText = TextView(themed)
    private val pausedRow = LinearLayout(themed)
    val resumeButton = chip("Resume", filled = true)
    val pausedStopButton = chip("Stop", filled = false)
    private val stoppedRow = LinearLayout(themed)
    val startButton = chip("Start", filled = true)
    private val inputRow = LinearLayout(themed)
    val micButton = GlyphView(themed, GlyphView.Kind.MIC, palette.onSurface)
    private val wave = WaveformView(themed, palette.accent) { mic.level() }
    private val micSlot = FrameLayout(themed)
    val field = EditText(themed)
    val sendButton = GlyphView(themed, GlyphView.Kind.SEND, palette.onAccent)
    private val menuRow = LinearLayout(themed)
    val closeButton = chip("Close Freefall", filled = false)
    val settingsButton = chip("Settings", filled = false)
    private val glass = Glass()

    private var state = BarState()
    private var shownReply = ""
    private var shield = false
    private val entering = ArrayList<View>()
    private val leaving = ArrayList<View>()

    // ---- what is drawn around the panel -------------------------------------------------
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cometPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val outline = Path()
    private val piece = Path()
    private val measure = PathMeasure()
    private val rect = RectF()

    /** 0 = at rest, 1 = at work: how strong the coloured glow is. Moves between the two. */
    private var glow = 0f
    private var glowAnimator: ValueAnimator? = null

    /** False when the user switched animations off. */
    var animated = true
        set(value) {
            field = value
            wave.animated = value
            orb.animated = value
            if (!value) {
                glowAnimator?.cancel()
                glow = if (atWork()) 1f else 0f
            }
            invalidate()
        }

    init {
        // Reachable for TalkBack, but the service filters this window out of what the model gets.
        contentDescription = "Freefall"
        clipChildren = false
        clipToPadding = false
        setWillNotDraw(false)

        panel.orientation = LinearLayout.VERTICAL
        panel.background = glass
        panel.clipToOutline = true
        addView(panel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // ---- the capsule: the mark, one line of status, the stop button --------------------
        capsule.orientation = LinearLayout.HORIZONTAL
        capsule.gravity = Gravity.CENTER_VERTICAL
        capsule.setPadding(dp(10), 0, dp(6), 0)
        capsule.minimumHeight = dp(CAPSULE_DP)
        capsule.addView(orb, LinearLayout.LayoutParams(dp(28), dp(28)))
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        statusText.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        statusText.maxLines = 1
        statusText.ellipsize = TextUtils.TruncateAt.END
        statusText.setPadding(dp(10), 0, dp(12), 0)
        capsule.addView(statusText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        stopButton.contentDescription = "Stop"
        stopButton.setOnClickListener { listener.onStop() }
        stopButton.setOnTouchListener(Press())
        capsule.addView(stopButton, LinearLayout.LayoutParams(dp(36), dp(36)))
        capsule.setOnTouchListener(CapsuleTouch())
        panel.addView(capsule, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(CAPSULE_DP)))

        // ---- a usage notice, shown for a while and then gone -------------------------------
        noticeText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        noticeText.setPadding(dp(16), 0, dp(16), dp(8))
        panel.addView(noticeText)

        // ---- the latest reply, at most four lines -----------------------------------------
        replyText.maxLines = 4
        replyText.setPadding(dp(16), 0, dp(16), dp(10))
        replyText.setLineSpacing(0f, 1.15f)
        replyText.setOnLongClickListener {
            listener.onCopyReply(state.reply)
            true
        }
        panel.addView(replyText)

        // ---- paused by you: resume or stop ------------------------------------------------
        pausedRow.orientation = LinearLayout.HORIZONTAL
        pausedRow.gravity = Gravity.END
        pausedRow.setPadding(dp(12), 0, dp(12), dp(10))
        pausedStopButton.setOnClickListener { listener.onStop() }
        resumeButton.setOnClickListener { listener.onResume() }
        pausedRow.addView(pausedStopButton, rowButton())
        pausedRow.addView(resumeButton, rowButton())
        panel.addView(pausedRow)

        // ---- stopped: start again ---------------------------------------------------------
        stoppedRow.orientation = LinearLayout.HORIZONTAL
        stoppedRow.gravity = Gravity.END
        stoppedRow.setPadding(dp(12), 0, dp(12), dp(10))
        startButton.setOnClickListener { listener.onStart() }
        stoppedRow.addView(startButton, rowButton())
        panel.addView(stoppedRow)

        // ---- the text field with the microphone and send ---------------------------------
        inputRow.orientation = LinearLayout.HORIZONTAL
        inputRow.gravity = Gravity.CENTER_VERTICAL
        inputRow.setPadding(dp(8), 0, dp(8), dp(10))
        micButton.contentDescription = "Microphone"
        micSlot.addView(micButton, LayoutParams(dp(40), dp(40), Gravity.CENTER))
        micSlot.addView(wave, LayoutParams(dp(40), dp(40), Gravity.CENTER))
        micSlot.setOnClickListener { listener.onMic() }
        inputRow.addView(micSlot, LinearLayout.LayoutParams(dp(44), dp(44)))
        field.hint = "Ask Freefall…"
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        field.maxLines = 1
        field.isSingleLine = true
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        field.imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        field.setPadding(dp(14), dp(8), dp(14), dp(8))
        field.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) listener.onFieldTap()
            false
        }
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEND) {
                send()
                true
            } else {
                false
            }
        }
        inputRow.addView(field, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(2); marginEnd = dp(6) })
        sendButton.contentDescription = "Send"
        sendButton.setOnClickListener { send() }
        sendButton.setOnTouchListener(Press())
        inputRow.addView(sendButton, LinearLayout.LayoutParams(dp(40), dp(40)))
        panel.addView(inputRow)

        // ---- after a long press on the capsule --------------------------------------------
        menuRow.orientation = LinearLayout.HORIZONTAL
        menuRow.gravity = Gravity.END
        menuRow.setPadding(dp(12), 0, dp(12), dp(10))
        settingsButton.setOnClickListener { listener.onSettings() }
        closeButton.setOnClickListener { listener.onClose() }
        menuRow.addView(settingsButton, rowButton())
        menuRow.addView(closeButton, rowButton())
        panel.addView(menuRow)

        applyPalette(palette)
        render(state)
        entering.clear()
        leaving.clear()
    }

    fun applyPalette(p: Palette) {
        palette = p
        orb.color = p.accent
        orb.dim = p.onSurfaceDim
        orb.amber = p.amber
        orb.invalidate()
        statusText.setTextColor(p.onSurface)
        // The stop button is the darkest thing on the bar, so the eye finds it first.
        stopButton.color = if (p.dark) 0xFF101114.toInt() else 0xFFFFFFFF.toInt()
        stopButton.disc = Palette.withAlpha(p.onSurface, 255)
        noticeText.setTextColor(p.onSurfaceDim)
        replyText.setTextColor(p.onSurface)
        micButton.color = p.onSurface
        micButton.disc = p.surfaceHigh
        wave.color = p.accent
        field.setTextColor(p.onSurface)
        field.setHintTextColor(p.onSurfaceDim)
        field.background = GradientDrawable().apply {
            cornerRadius = 22f * density
            setColor(p.surfaceHigh)
        }
        sendButton.color = p.onAccent
        sendButton.disc = p.accent
        style(resumeButton, true)
        style(startButton, true)
        style(pausedStopButton, false)
        style(closeButton, false)
        style(settingsButton, false)
        paintGlass()
        invalidate()
    }

    private fun paintGlass() {
        glass.fill = palette.surface
        glass.dark = palette.dark
        // Amber while the user is in control, the light on the glass's edge otherwise.
        glass.rim = if (state.agent == AgentState.PAUSED_BY_USER) palette.amber else 0
        glass.invalidateSelf()
    }

    fun render(s: BarState) {
        val was = state
        state = s
        val paused = s.agent == AgentState.PAUSED_BY_USER
        val stopped = s.agent == AgentState.STOPPED
        val mode = when {
            stopped -> OrbView.Mode.STOPPED
            paused -> OrbView.Mode.PAUSED
            s.listening -> OrbView.Mode.LISTENING
            s.working -> OrbView.Mode.WORKING
            else -> OrbView.Mode.READY
        }
        // A new kind of state brings its words in from below; a new word of the same state just appears.
        setStatus(s.statusLine, swap = mode != orb.mode)
        orb.mode = mode
        // The stop button is there while the agent can act; the paused row has its own Stop.
        vis(stopButton, s.agent == AgentState.RUNNING)
        capsule.setPadding(dp(10), 0, if (s.agent == AgentState.RUNNING) dp(6) else dp(4), 0)
        vis(noticeText, s.notice.isNotEmpty())
        show(noticeText, s.notice)
        val reply = s.reply.trim()
        vis(replyText, s.expanded && reply.isNotEmpty())
        replyText.setTextSize(TypedValue.COMPLEX_UNIT_SP, s.replySp.toFloat())
        if (shownReply != reply) {
            shownReply = reply
            replyText.text = reply
            // Keep the end of a long reply in view: the newest words matter most.
            replyText.post { keepTail() }
        }
        vis(pausedRow, paused)
        vis(stoppedRow, stopped)
        vis(inputRow, s.expanded)
        vis(menuRow, s.menu)
        micButton.visibility = if (s.listening) INVISIBLE else VISIBLE
        wave.visibility = if (s.listening) VISIBLE else INVISIBLE
        if (s.listening) wave.invalidate()
        micSlot.contentDescription = if (s.listening) "Mute the microphone" else "Microphone"
        if (was.agent != s.agent) paintGlass()
        glowTo(if (atWork()) 1f else 0f)
        invalidate()
    }

    private fun atWork(): Boolean = state.working && state.agent == AgentState.RUNNING

    private fun setStatus(value: String, swap: Boolean) {
        statusText.contentDescription = value
        if (statusText.text.toString() == value) return
        statusText.animate().cancel()
        statusText.text = value
        // A TextView whose width is given by its row does not ask for a new layout when its
        // text changes, and then answers the next measure with the width of the old words.
        statusText.requestLayout()
        if (swap && animated && isShown) {
            statusText.alpha = 0f
            statusText.translationY = dp(7).toFloat()
            statusText.animate().alpha(1f).translationY(0f).setDuration(200).start()
        } else {
            statusText.alpha = 1f
            statusText.translationY = 0f
        }
    }

    /** Shows or hides a row now, and remembers it so that [animateRows] can fade it in or out. */
    private fun vis(v: View, show: Boolean) {
        if (v === stopButton) {
            // Not a row: it comes and goes with the state, and keeps the give of a finger on it.
            v.visibility = if (show) VISIBLE else GONE
            return
        }
        v.animate().cancel()
        val was = v.visibility == VISIBLE
        v.visibility = if (show) VISIBLE else GONE
        v.alpha = 1f
        v.translationY = 0f
        entering.remove(v)
        leaving.remove(v)
        if (show && !was) entering.add(v) else if (!show && was) leaving.add(v)
    }

    /**
     * Called right after [render] when the panel is about to move to its new shape: the rows
     * that just appeared fade in, the rows that just went stay for a moment and fade out.
     */
    fun animateRows(moving: Boolean) {
        if (!moving || !animated) {
            entering.clear()
            leaving.clear()
            return
        }
        for (v in entering) {
            v.alpha = 0f
            v.translationY = -dp(6).toFloat()
            v.animate().alpha(1f).translationY(0f).setStartDelay(50).setDuration(190).start()
        }
        for (v in leaving) {
            v.visibility = VISIBLE
            v.animate().alpha(0f).setStartDelay(0).setDuration(100).withEndAction {
                v.visibility = GONE
                v.alpha = 1f
            }.start()
        }
        entering.clear()
        leaving.clear()
    }

    private fun keepTail() {
        val layout = replyText.layout ?: return
        val full = shownReply
        if (replyText.text.toString() != full) return
        val lines = layout.lineCount
        if (lines > 4) {
            val start = layout.getLineStart(lines - 4)
            replyText.text = full.substring(start.coerceIn(0, full.length)).trimStart()
        }
    }

    /** setText fires an accessibility event even for the same text; skip it when nothing changed. */
    private fun show(v: TextView, value: String) {
        if (v.text.toString() != value) {
            v.text = value
            // See setStatus: the pill is as wide as its words, so the words must be measured anew.
            v.requestLayout()
        }
    }

    private fun send() {
        val text = field.text.toString().trim()
        if (text.isEmpty()) return
        field.setText("")
        listener.onSend(text)
    }

    // ---- size and place ----------------------------------------------------------------

    /**
     * How large the panel wants to be for what it shows now: exactly [maxWidth] wide, or, when
     * [exact] is false, as narrow as its rows allow up to that width. Returns width and height.
     */
    fun measurePanel(maxWidth: Int, exact: Boolean): Pair<Int, Int> {
        panel.measure(
            MeasureSpec.makeMeasureSpec(maxWidth, if (exact) MeasureSpec.EXACTLY else MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        return panel.measuredWidth to panel.measuredHeight
    }

    /** True while the window covers the app above the keyboard; see the class comment. */
    fun setShield(on: Boolean) {
        shield = on
    }

    /** At rest: the window is the panel and its halo, and the panel is as high as its rows. */
    fun placeSettled(width: Int) {
        val lp = panel.layoutParams as LayoutParams
        lp.width = width
        lp.height = LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = halo
        lp.topMargin = halo
        lp.bottomMargin = halo
        panel.layoutParams = lp
    }

    /** On the way from one shape to another: the panel's box inside a window that holds both. */
    fun placeMoving(left: Int, top: Int, width: Int, height: Int) {
        val lp = panel.layoutParams as LayoutParams
        lp.width = width
        lp.height = height
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = left
        lp.topMargin = top
        lp.bottomMargin = 0
        panel.layoutParams = lp
        invalidate()
    }

    /** Where the panel sits inside the window while the window covers the app above the keyboard. */
    fun placePanel(width: Int, left: Int, top: Int, bottom: Boolean, bottomMargin: Int) {
        val lp = panel.layoutParams as LayoutParams
        lp.width = width
        lp.height = LayoutParams.WRAP_CONTENT
        lp.gravity = (if (bottom) Gravity.BOTTOM else Gravity.TOP) or Gravity.START
        lp.leftMargin = left
        lp.topMargin = if (bottom) 0 else top
        lp.bottomMargin = if (bottom) bottomMargin else 0
        panel.layoutParams = lp
    }

    // ---- the shadow, the glow and the light that runs around the edge --------------------

    private fun glowTo(target: Float) {
        if (!animated || !isShown) {
            glowAnimator?.cancel()
            glow = target
            return
        }
        if (glowAnimator?.isRunning == true && glowTarget == target) return
        if (glow == target) return
        glowAnimator?.cancel()
        glowTarget = target
        glowAnimator = ValueAnimator.ofFloat(glow, target).apply {
            duration = 320
            addUpdateListener {
                glow = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private var glowTarget = 0f

    override fun dispatchDraw(canvas: Canvas) {
        val r = RADIUS_DP * density
        rect.set(panel.left.toFloat(), panel.top.toFloat(), panel.right.toFloat(), panel.bottom.toFloat())
        val now = SystemClock.uptimeMillis()
        if (rect.width() > 0f && rect.height() > 0f) {
            outline.rewind()
            outline.addRoundRect(rect, r, r, Path.Direction.CW)
            // Only what lies outside the panel: the glass itself stays as see-through as it is set.
            canvas.save()
            canvas.clipOutPath(outline)
            shadowPaint.color = 0xFF000000.toInt()
            shadowPaint.setShadowLayer(halo * 0.62f, 0f, halo * 0.18f, if (palette.dark) 0x8C000000.toInt() else 0x42000000)
            canvas.drawPath(outline, shadowPaint)
            if (glow > 0.01f) {
                val beat = if (animated) 0.72f + 0.28f * sin(now / 420f) else 0.85f
                shadowPaint.setShadowLayer(halo * 0.8f, 0f, 0f, Palette.withAlpha(palette.accent, (190 * glow * beat).toInt()))
                canvas.drawPath(outline, shadowPaint)
            }
            canvas.restore()
        }
        super.dispatchDraw(canvas)
        if (glow > 0.01f && animated && rect.width() > 0f) {
            comet(canvas, now)
        }
        if (animated && isShown && atWork()) postInvalidateOnAnimation()
    }

    /** A point of light that travels around the panel's edge while the agent works, with a tail behind it. */
    private fun comet(canvas: Canvas, now: Long) {
        val inset = density
        rect.inset(inset, inset)
        val r = RADIUS_DP * density - inset
        outline.rewind()
        outline.addRoundRect(rect, r, r, Path.Direction.CW)
        measure.setPath(outline, true)
        val length = measure.length
        if (length <= 0f) return
        val head = length * ((now % COMET_MS) / COMET_MS.toFloat())
        cometPaint.strokeWidth = 2f * density
        for (i in 0 until TAIL.size) {
            cometPaint.color = Palette.withAlpha(palette.accent, (TAIL_ALPHA[i] * glow).toInt())
            val from = head - length * TAIL[i]
            piece.rewind()
            if (from >= 0f) {
                measure.getSegment(from, head, piece, true)
            } else {
                measure.getSegment(from + length, length, piece, true)
                canvas.drawPath(piece, cometPaint)
                piece.rewind()
                measure.getSegment(0f, head, piece, true)
            }
            canvas.drawPath(piece, cometPaint)
        }
    }

    /** The panel's background: tinted glass with light on its upper edge. */
    private inner class Glass : Drawable() {
        var fill = 0
        var dark = false

        /** A colour for the whole edge (amber while paused), or 0 for the glass's own light. */
        var rim = 0
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val box = RectF()
        private var sheen: Shader? = null
        private var edge: Shader? = null
        private var builtFor = -1
        private var builtDark = false

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val r = RADIUS_DP * density
            if (builtFor != b.height() || builtDark != dark) {
                builtFor = b.height()
                builtDark = dark
                val h = b.height().toFloat()
                val top = max(CAPSULE_DP * density, 1f)
                sheen = LinearGradient(0f, 0f, 0f, top, if (dark) 0x1FFFFFFF else 0x66FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
                edge = LinearGradient(
                    0f, 0f, 0f, h,
                    if (dark) 0x66FFFFFF else 0xE6FFFFFF.toInt(), if (dark) 0x14FFFFFF else 0x24000000,
                    Shader.TileMode.CLAMP,
                )
            }
            box.set(b)
            paint.style = Paint.Style.FILL
            paint.shader = null
            paint.color = fill
            canvas.drawRoundRect(box, r, r, paint)
            paint.shader = sheen
            paint.color = 0xFFFFFFFF.toInt()
            canvas.drawRoundRect(box, r, r, paint)
            paint.style = Paint.Style.STROKE
            val w = if (rim != 0) 2f * density else density
            paint.strokeWidth = w
            box.inset(w / 2f, w / 2f)
            if (rim != 0) {
                paint.shader = null
                paint.color = rim
            } else {
                paint.shader = edge
            }
            canvas.drawRoundRect(box, r - w / 2f, r - w / 2f, paint)
            paint.shader = null
        }

        override fun getOutline(outline: Outline) {
            outline.setRoundRect(bounds, RADIUS_DP * density)
        }

        override fun setAlpha(alpha: Int) = Unit

        override fun setColorFilter(colorFilter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    // ---- touches -----------------------------------------------------------------------

    private var outsideDownX = 0f
    private var outsideDownY = 0f
    private var outsideDownAt = 0L
    private var outsideMoved = false
    private var outside = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            outside = false
            if (!inPanel(ev.x, ev.y)) {
                // In the halo, or in the room a moving panel needs: not the bar's. Nobody gets
                // it, and the controller hears of it as a touch on the screen.
                if (!shield) return false
                listener.onOwnTouch()
                outside = true
                outsideDownX = ev.rawX
                outsideDownY = ev.rawY
                outsideDownAt = ev.eventTime
                outsideMoved = false
                listener.onOutsideDown()
                return true
            }
            listener.onOwnTouch()
        } else if (outside) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE ->
                    if (abs(ev.rawX - outsideDownX) > slop || abs(ev.rawY - outsideDownY) > slop) outsideMoved = true
                MotionEvent.ACTION_UP -> {
                    outside = false
                    val tap = !outsideMoved && ev.eventTime - outsideDownAt < ViewConfiguration.getLongPressTimeout()
                    listener.onOutsideUp(outsideDownX, outsideDownY, tap)
                }
                MotionEvent.ACTION_CANCEL -> outside = false
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun inPanel(x: Float, y: Float): Boolean =
        x >= panel.left && x < panel.right && y >= panel.top && y < panel.bottom

    /** A button gives a little under the finger. */
    private inner class Press : OnTouchListener {
        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            if (!animated) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.86f).scaleY(0.86f).setDuration(80).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
            }
            return false
        }
    }

    /** A tap toggles the bar, a drag moves it, a long press opens Close and Settings. */
    private inner class CapsuleTouch : OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var dragging = false
        private var longPressed = false
        private val longPress = Runnable {
            longPressed = true
            listener.onCapsuleLongPress()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    lastX = downX
                    lastY = downY
                    dragging = false
                    longPressed = false
                    v.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) {
                        dragging = true
                        v.removeCallbacks(longPress)
                    }
                    if (dragging) {
                        listener.onDrag((e.rawX - lastX).toInt(), (e.rawY - lastY).toInt())
                        lastX += (e.rawX - lastX).toInt()
                        lastY += (e.rawY - lastY).toInt()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPress)
                    if (dragging) listener.onDragEnd() else if (!longPressed) listener.onCapsuleTap()
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPress)
                    if (dragging) listener.onDragEnd()
                }
            }
            return true
        }
    }

    // ---- small things ------------------------------------------------------------------

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()

    private fun rowButton() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.WRAP_CONTENT, dp(40),
    ).apply { marginStart = dp(8) }

    private fun chip(label: String, filled: Boolean): TextView = TextView(themed).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        gravity = Gravity.CENTER
        setPadding(dp(18), 0, dp(18), 0)
        minWidth = dp(72)
        maxLines = 1
        isClickable = true
        tag = filled
    }

    private fun style(v: TextView, filled: Boolean) {
        v.setTextColor(if (filled) palette.onAccent else palette.onSurface)
        v.background = GradientDrawable().apply {
            cornerRadius = 20f * density
            if (filled) setColor(palette.accent) else {
                setColor(palette.surfaceHigh)
                setStroke(dp(1), palette.outline)
            }
        }
    }

    companion object {
        const val HALO_DP = 14
        const val CAPSULE_DP = 48
        const val RADIUS_DP = 24f
        const val COMET_MS = 2200L

        /** How far behind the head each piece of the tail starts, as a part of the way round, and how bright it is. */
        private val TAIL = floatArrayOf(0.22f, 0.13f, 0.05f)
        private val TAIL_ALPHA = intArrayOf(50, 120, 255)
    }
}
