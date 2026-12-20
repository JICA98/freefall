package dev.zenithblue.freefall.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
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
 * The command bar (docs/08 §2): one rounded panel that is a capsule when collapsed and grows
 * a reply, a text field and its buttons when expanded. It lives in its own overlay window.
 *
 * The view is the window's whole content. While the user types, the window is stretched over
 * the app above the keyboard and this view tells its listener about touches that land next
 * to the panel; at all other times the window is exactly as large as the panel.
 */
@SuppressLint("ViewConstructor")
class CommandBarView(
    base: Context,
    private var palette: Palette,
    private val mic: MicStub,
    private val listener: Listener,
) : FrameLayout(base) {

    interface Listener {
        /** Any touch on the bar's window; it is ours, not the user taking over the app below. */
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

    val panel = LinearLayout(themed)
    val capsule = LinearLayout(themed)
    private val logo = GlyphView(themed, GlyphView.Kind.LOGO, palette.accent)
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
    private val shimmer = ShimmerView(themed, palette.accent)
    private val background = GradientDrawable()

    private var state = BarState()
    private var shownReply = ""
    private var shield = false

    /** False when the user switched animations off. */
    var animated = true
        set(value) {
            field = value
            wave.animated = value
            shimmer.animated = value
        }

    init {
        // Reachable for TalkBack, but the service filters this window out of what the model gets.
        contentDescription = "Freefall"
        clipChildren = false
        clipToPadding = false

        panel.orientation = LinearLayout.VERTICAL
        panel.background = background
        panel.clipToOutline = true
        panel.elevation = 6f * density
        addView(panel, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // ---- the capsule: logo, one line of status, the stop square ----------------------
        capsule.orientation = LinearLayout.HORIZONTAL
        capsule.gravity = Gravity.CENTER_VERTICAL
        capsule.setPadding(dp(12), 0, dp(6), 0)
        capsule.minimumHeight = dp(48)
        capsule.addView(logo, LinearLayout.LayoutParams(dp(24), dp(24)))
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        statusText.maxLines = 1
        statusText.ellipsize = TextUtils.TruncateAt.END
        statusText.setPadding(dp(10), 0, dp(8), 0)
        capsule.addView(statusText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        stopButton.contentDescription = "Stop"
        stopButton.setOnClickListener { listener.onStop() }
        capsule.addView(stopButton, LinearLayout.LayoutParams(dp(40), dp(40)))
        capsule.setOnTouchListener(CapsuleTouch())
        panel.addView(capsule, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))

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

        panel.addView(shimmer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(2)))
        applyPalette(palette)
        render(state)
    }

    fun applyPalette(p: Palette) {
        palette = p
        logo.color = p.accent
        statusText.setTextColor(p.onSurface)
        stopButton.color = p.onSurface
        stopButton.disc = p.surfaceHigh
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
        shimmer.color = p.accent
        style(resumeButton, true)
        style(startButton, true)
        style(pausedStopButton, false)
        style(closeButton, false)
        style(settingsButton, false)
        paintBackground()
        invalidate()
    }

    private fun paintBackground() {
        background.cornerRadius = 24f * density
        background.setColor(palette.surface)
        // Amber while the user is in control, a hairline otherwise.
        if (state.agent == AgentState.PAUSED_BY_USER) {
            background.setStroke(dp(2), palette.amber)
        } else {
            background.setStroke(dp(1), palette.outline)
        }
    }

    fun render(s: BarState) {
        val was = state
        state = s
        show(statusText, s.statusLine)
        statusText.contentDescription = s.statusLine
        val paused = s.agent == AgentState.PAUSED_BY_USER
        val stopped = s.agent == AgentState.STOPPED
        // The stop square is there while the agent can act; the paused row has its own Stop.
        stopButton.visibility = if (s.agent == AgentState.RUNNING) VISIBLE else GONE
        noticeText.visibility = if (s.notice.isNotEmpty()) VISIBLE else GONE
        show(noticeText, s.notice)
        val reply = s.reply.trim()
        replyText.visibility = if (s.expanded && reply.isNotEmpty()) VISIBLE else GONE
        replyText.setTextSize(TypedValue.COMPLEX_UNIT_SP, s.replySp.toFloat())
        if (shownReply != reply) {
            shownReply = reply
            replyText.text = reply
            // Keep the end of a long reply in view: the newest words matter most.
            replyText.post { keepTail() }
        }
        pausedRow.visibility = if (paused) VISIBLE else GONE
        stoppedRow.visibility = if (stopped) VISIBLE else GONE
        inputRow.visibility = if (s.expanded) VISIBLE else GONE
        menuRow.visibility = if (s.menu) VISIBLE else GONE
        micButton.visibility = if (s.listening) INVISIBLE else VISIBLE
        wave.visibility = if (s.listening) VISIBLE else INVISIBLE
        if (s.listening) wave.invalidate()
        micSlot.contentDescription = if (s.listening) "Mute the microphone" else "Microphone"
        val shimmering = s.working && s.agent == AgentState.RUNNING
        shimmer.visibility = if (shimmering) VISIBLE else INVISIBLE
        if (shimmering) shimmer.invalidate()
        if (was.agent != s.agent) paintBackground()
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
        if (v.text.toString() != value) v.text = value
    }

    private fun send() {
        val text = field.text.toString().trim()
        if (text.isEmpty()) return
        field.setText("")
        listener.onSend(text)
    }

    /** True while the window covers the app above the keyboard; see the class comment. */
    fun setShield(on: Boolean) {
        shield = on
    }

    /** Where the panel sits inside the window when the window is larger than it. */
    fun placePanel(width: Int, left: Int, top: Int, bottom: Boolean, bottomMargin: Int) {
        val lp = panel.layoutParams as LayoutParams
        lp.width = width
        lp.gravity = (if (bottom) Gravity.BOTTOM else Gravity.TOP) or Gravity.START
        lp.leftMargin = left
        lp.topMargin = if (bottom) 0 else top
        lp.bottomMargin = if (bottom) bottomMargin else 0
        panel.layoutParams = lp
    }

    // ---- touches -----------------------------------------------------------------------

    private var outsideDownX = 0f
    private var outsideDownY = 0f
    private var outsideDownAt = 0L
    private var outsideMoved = false
    private var outside = false

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            listener.onOwnTouch()
            outside = shield && !inPanel(ev.x, ev.y)
            if (outside) {
                outsideDownX = ev.rawX
                outsideDownY = ev.rawY
                outsideDownAt = ev.eventTime
                outsideMoved = false
                listener.onOutsideDown()
                return true
            }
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
}
