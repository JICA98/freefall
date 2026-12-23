package dev.zenithblue.freefall.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.provider.Settings as SystemSettings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.zenithblue.freefall.exec.ModelDownload
import dev.zenithblue.freefall.overlay.Palette
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** The colours of the setup cards: a sky that Freefall falls through, light or dark with the phone. */
class Sky(context: Context, val accent: Int, val onAccent: Int) {
    val dark: Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    val top: Int = if (dark) 0xFF0B1D40.toInt() else 0xFFCBE2FF.toInt()
    val bottom: Int = if (dark) 0xFF0B0D12.toInt() else 0xFFF8FBFF.toInt()
    val ink: Int = if (dark) 0xFFEEF3FF.toInt() else 0xFF0F1B2D.toInt()
    val inkDim: Int = if (dark) 0xFFB3C0D6.toInt() else 0xFF3F4F66.toInt()
    val card: Int = if (dark) 0x1FFFFFFF else 0xB8FFFFFF.toInt()
    val cardLine: Int = if (dark) 0x33FFFFFF else 0x24102040
    val ok: Int = if (dark) 0xFF86E3A6.toInt() else 0xFF1B6E36.toInt()
    val warn: Int = if (dark) 0xFFFFA8A0.toInt() else 0xFFB3261E.toInt()
    val streak: Int = if (dark) 0xFFFFFFFF.toInt() else 0xFFFFFFFF.toInt()

    companion object {
        /** False when the user switched animations off in the system settings (docs/08 §9). */
        fun animationsOn(context: Context): Boolean = try {
            SystemSettings.Global.getFloat(context.contentResolver, SystemSettings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
        } catch (e: Exception) {
            true
        }
    }
}

/** The page behind the cards: the sky, from its colour at the top to almost nothing at the bottom. */
@SuppressLint("ViewConstructor")
class SkyBackdrop(context: Context, private val sky: Sky) : FrameLayout(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        setWillNotDraw(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        paint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), intArrayOf(sky.top, sky.bottom, sky.bottom), floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}

/**
 * The picture at the top of each setup card, drawn in code: Freefall's mark falling through
 * its ring, a finger pressing a row, the model with its download ring, a voice, and the bar
 * with its stop button. It moves; with animations switched off it shows one still frame.
 */
@SuppressLint("ViewConstructor")
class HeroView(context: Context, private val sky: Sky) : View(context) {
    var animated = true

    /** How much of the model is on the phone (0..1) and what the download is doing; card 3 draws them. */
    var progress = 0f
        set(value) {
            field = value
            if (!animated) invalidate()
        }
    var phase = ModelDownload.Phase.IDLE
        set(value) {
            field = value
            if (!animated) invalidate()
        }

    private var step = 0
    private var previous = -1
    private var switchedAt = 0L
    private var shownProgress = 0f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val path = Path()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(step: Int, animate: Boolean) {
        if (step == this.step) return
        previous = if (animate && animated) this.step else -1
        this.step = step
        switchedAt = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val t = if (animated) (now % 3_600_000L) / 1000f else STILL_T
        val cx = width / 2f
        val cy = height / 2f
        val u = min(width, height) / 2f * 0.62f
        shownProgress = if (animated) shownProgress + (progress - shownProgress) * 0.12f else progress
        if (abs(progress - shownProgress) < 0.0005f) shownProgress = progress

        halo(canvas, cx, cy, u)
        streaks(canvas, t)
        val k = if (previous >= 0) ((now - switchedAt) / SWITCH_MS).coerceIn(0f, 1f) else 1f
        if (k < 1f) {
            scene(canvas, previous, cx, cy, u * (1f - 0.08f * k), t, 1f - k)
            scene(canvas, step, cx, cy, u * (0.92f + 0.08f * k), t, k)
        } else {
            previous = -1
            scene(canvas, step, cx, cy, u, t, 1f)
        }
        if (animated && isShown) postInvalidateOnAnimation()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Inside the view's own box, so the glow ends in nothing and not at an edge.
        val r = min(w, h) / 2f
        if (r <= 0f) return
        glow.shader = RadialGradient(
            w / 2f, h / 2f, r,
            intArrayOf(Palette.withAlpha(sky.accent, if (sky.dark) 70 else 46), Palette.withAlpha(sky.accent, 0)),
            null, Shader.TileMode.CLAMP,
        )
    }

    private fun halo(canvas: Canvas, cx: Float, cy: Float, u: Float) {
        if (glow.shader != null) canvas.drawCircle(cx, cy, u / 0.62f, glow)
    }

    /** Thin lines of air rushing past, upward: what falling looks like from the inside. */
    private fun streaks(canvas: Canvas, t: Float) {
        val h = height.toFloat()
        val w = width.toFloat()
        line.color = sky.streak
        for (i in 0 until STREAKS) {
            val seed = i * 0.6180339f
            val x = w * ((seed * 7.13f) % 1f)
            val speed = 0.22f + 0.5f * ((seed * 3.7f) % 1f)
            val len = h * (0.06f + 0.1f * ((seed * 5.3f) % 1f))
            val y = h - ((t * speed + seed * 9.1f) % 1.3f) * h
            // Fainter near the picture in the middle, so they stay in the background.
            val side = abs(x - w / 2f) / (w / 2f)
            // And they come out of nothing at the bottom and go into nothing at the top.
            val mid = y + len / 2f
            val edge = (min(mid, h - mid) / (h * 0.22f)).coerceIn(0f, 1f)
            line.alpha = ((if (sky.dark) 34 else 150) * (0.25f + 0.75f * side) * edge).toInt()
            line.strokeWidth = resources.displayMetrics.density * (1f + ((seed * 2.9f) % 1f))
            canvas.drawLine(x, y, x, y + len, line)
        }
        line.alpha = 255
    }

    private fun scene(canvas: Canvas, which: Int, cx: Float, cy: Float, u: Float, t: Float, alpha: Float) {
        if (alpha <= 0f) return
        val layer = if (alpha < 1f) canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (alpha * 255).toInt()) else -1
        when (which) {
            0 -> mark(canvas, cx, cy, u, t)
            1 -> finger(canvas, cx, cy, u, t)
            2 -> model(canvas, cx, cy, u, t)
            3 -> voice(canvas, cx, cy, u, t)
            else -> bar(canvas, cx, cy, u, t)
        }
        if (layer >= 0) canvas.restoreToCount(layer)
    }

    /** Freefall's mark: a dot that falls through a ring, again and again. */
    private fun mark(canvas: Canvas, cx: Float, cy: Float, u: Float, t: Float) {
        val r = u * 0.72f
        val p = if (animated) (t / 1.7f) % 1f else 0.5f
        // Slow at the top, fast through the ring: a fall.
        val fall = p * p * (3f - 2f * p)
        val y = if (animated) cy + (fall * 2f - 1f) * r * 2.3f else cy + r * 0.12f
        val near = exp(-((y - cy) / (r * 0.55f)) * ((y - cy) / (r * 0.55f)))
        val seen = if (animated) (p / 0.16f).coerceAtMost(1f) * ((1f - p) / 0.2f).coerceAtMost(1f) else 1f

        line.color = sky.accent
        line.strokeWidth = u * 0.13f
        canvas.drawCircle(cx, cy, r * (1f + 0.07f * near), line)

        if (animated) {
            for (i in 1..6) {
                fill.color = Palette.withAlpha(sky.accent, (seen * 90 * (1f - i / 7f)).toInt())
                canvas.drawCircle(cx, y - i * r * 0.2f * (0.4f + fall), r * 0.3f * (1f - i / 9f), fill)
            }
        }
        fill.color = Palette.withAlpha(sky.accent, (seen * 255).toInt())
        canvas.drawCircle(cx, y, r * 0.32f, fill)
        fill.color = Palette.withAlpha(0xFFFFFFFF.toInt(), (seen * 110).toInt())
        canvas.drawCircle(cx - r * 0.09f, y - r * 0.1f, r * 0.1f, fill)
    }

    /** A phone, and the agent's finger pressing one row after the other. */
    private fun finger(canvas: Canvas, cx: Float, cy: Float, u: Float, t: Float) {
        val w = u * 1.25f
        val h = u * 2.1f
        rect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        fill.color = sky.card
        canvas.drawRoundRect(rect, u * 0.2f, u * 0.2f, fill)
        line.color = sky.ink
        line.strokeWidth = u * 0.055f
        canvas.drawRoundRect(rect, u * 0.2f, u * 0.2f, line)

        val period = 2.2f
        val p = if (animated) (t / period) % 1f else 0.7f
        val target = if (animated) (t / period).toInt() % ROWS else 1
        val from = (target + ROWS - 1) % ROWS
        fun rowY(i: Int) = cy - h * 0.26f + i * h * 0.26f
        val pressed = p > 0.46f
        for (i in 0 until ROWS) {
            rect.set(cx - w * 0.36f, rowY(i) - h * 0.075f, cx + w * 0.36f, rowY(i) + h * 0.075f)
            fill.color = if (i == target && pressed) Palette.withAlpha(sky.accent, 90) else Palette.withAlpha(sky.inkDim, 46)
            canvas.drawRoundRect(rect, h * 0.05f, h * 0.05f, fill)
        }
        val move = ease((p / 0.42f).coerceAtMost(1f))
        val fy = rowY(from) + (rowY(target) - rowY(from)) * move
        val fx = cx + w * 0.16f
        if (p > 0.46f) {
            val ring = ((p - 0.46f) / 0.5f).coerceAtMost(1f)
            line.color = Palette.withAlpha(sky.accent, ((1f - ring) * 200).toInt())
            line.strokeWidth = u * 0.045f
            canvas.drawCircle(fx, fy, u * (0.14f + 0.42f * ring), line)
        }
        val press = if (p in 0.42f..0.56f) 0.82f else 1f
        fill.color = sky.accent
        canvas.drawCircle(fx, fy, u * 0.15f * press, fill)
        line.color = 0xFFFFFFFF.toInt()
        line.strokeWidth = u * 0.035f
        canvas.drawCircle(fx, fy, u * 0.15f * press, line)
    }

    /** The model as a chip, the download as a ring around it. */
    private fun model(canvas: Canvas, cx: Float, cy: Float, u: Float, t: Float) {
        val ring = u * 1.12f
        line.strokeWidth = u * 0.1f
        line.color = Palette.withAlpha(sky.inkDim, 50)
        canvas.drawCircle(cx, cy, ring, line)
        val done = phase == ModelDownload.Phase.DONE
        val part = if (done) 1f else shownProgress
        if (part > 0f) {
            rect.set(cx - ring, cy - ring, cx + ring, cy + ring)
            line.color = if (phase == ModelDownload.Phase.FAILED) sky.warn else sky.accent
            canvas.drawArc(rect, -90f, 360f * part.coerceAtLeast(0.01f), false, line)
            if (phase == ModelDownload.Phase.RUNNING && animated) {
                val a = (-90f + 360f * part) * PI.toFloat() / 180f
                val beat = 0.5f + 0.5f * sin(t * 5f)
                fill.color = Palette.withAlpha(sky.accent, (70 + 80 * beat).toInt())
                canvas.drawCircle(cx + ring * cos(a), cy + ring * sin(a), u * (0.1f + 0.05f * beat), fill)
            }
        }

        val s = u * 0.56f
        rect.set(cx - s, cy - s, cx + s, cy + s)
        fill.color = sky.card
        canvas.drawRoundRect(rect, s * 0.3f, s * 0.3f, fill)
        line.color = sky.ink
        line.strokeWidth = u * 0.055f
        canvas.drawRoundRect(rect, s * 0.3f, s * 0.3f, line)
        for (i in -1..1) {
            val o = i * s * 0.5f
            canvas.drawLine(cx + o, cy - s, cx + o, cy - s - u * 0.16f, line)
            canvas.drawLine(cx + o, cy + s, cx + o, cy + s + u * 0.16f, line)
            canvas.drawLine(cx - s, cy + o, cx - s - u * 0.16f, cy + o, line)
            canvas.drawLine(cx + s, cy + o, cx + s + u * 0.16f, cy + o, line)
        }

        line.strokeWidth = u * 0.09f
        path.reset()
        if (done) {
            line.color = sky.ok
            path.moveTo(cx - s * 0.42f, cy + s * 0.02f)
            path.lineTo(cx - s * 0.1f, cy + s * 0.34f)
            path.lineTo(cx + s * 0.46f, cy - s * 0.3f)
        } else {
            line.color = sky.accent
            val bob = if (phase == ModelDownload.Phase.RUNNING && animated) s * 0.1f * sin(t * 4f) else 0f
            path.moveTo(cx, cy - s * 0.42f + bob)
            path.lineTo(cx, cy + s * 0.36f + bob)
            path.moveTo(cx - s * 0.32f, cy + s * 0.04f + bob)
            path.lineTo(cx, cy + s * 0.38f + bob)
            path.lineTo(cx + s * 0.32f, cy + s * 0.04f + bob)
        }
        canvas.drawPath(path, line)
    }

    /** A voice: bars that rise and fall. */
    private fun voice(canvas: Canvas, cx: Float, cy: Float, u: Float, t: Float) {
        line.color = Palette.withAlpha(sky.inkDim, 50)
        line.strokeWidth = u * 0.06f
        canvas.drawCircle(cx, cy, u * 1.12f, line)
        line.color = sky.accent
        line.strokeWidth = u * 0.13f
        val gap = u * 0.24f
        for (i in -BARS / 2..BARS / 2) {
            val shape = 1f - abs(i) / (BARS / 2f + 1f)
            val v = 0.5f + 0.5f * sin(t * (5.3f + i * 0.7f) + i * 1.3f)
            val h = u * (0.12f + 0.62f * shape * (0.35f + 0.65f * v))
            canvas.drawLine(cx + i * gap, cy - h, cx + i * gap, cy + h, line)
        }
    }

    /** The bar as it floats over an app, with Stop always on it. */
    private fun bar(canvas: Canvas, cx: Float, cy: Float, u: Float, t: Float) {
        val w = u * 2.9f
        val h = u * 0.86f
        rect.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        fill.color = Palette.withAlpha(sky.accent, if (sky.dark) 60 else 40)
        rect.inset(-u * 0.1f, -u * 0.1f)
        canvas.drawRoundRect(rect, h, h, fill)
        rect.inset(u * 0.1f, u * 0.1f)
        fill.color = if (sky.dark) 0xFF1B2333.toInt() else 0xF2FFFFFF.toInt()
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        line.color = sky.cardLine
        line.strokeWidth = u * 0.03f
        canvas.drawRoundRect(rect, h / 2f, h / 2f, line)

        val ox = rect.left + h / 2f
        line.color = sky.accent
        line.strokeWidth = u * 0.06f
        canvas.drawCircle(ox, cy, h * 0.27f, line)
        val p = if (animated) (t / 1.1f) % 1f else 0.55f
        fill.color = Palette.withAlpha(sky.accent, (255 * (1f - abs(p - 0.5f) * 1.6f).coerceIn(0f, 1f)).toInt())
        canvas.drawCircle(ox, cy + (p - 0.5f) * h * 0.7f, h * 0.11f, fill)

        fill.color = Palette.withAlpha(sky.ink, 200)
        rect.set(ox + h * 0.5f, cy - h * 0.08f, ox + h * 0.5f + w * 0.3f, cy + h * 0.08f)
        canvas.drawRoundRect(rect, h * 0.08f, h * 0.08f, fill)

        val sx = cx + w / 2f - h / 2f
        val beat = if (animated) (t / 1.8f) % 1f else 0.3f
        line.color = Palette.withAlpha(sky.ink, ((1f - beat) * 120).toInt())
        line.strokeWidth = u * 0.04f
        canvas.drawCircle(sx, cy, h * (0.34f + 0.3f * beat), line)
        fill.color = sky.ink
        canvas.drawCircle(sx, cy, h * 0.34f, fill)
        fill.color = if (sky.dark) 0xFF1B2333.toInt() else 0xFFFFFFFF.toInt()
        val q = h * 0.12f
        rect.set(sx - q, cy - q, sx + q, cy + q)
        canvas.drawRoundRect(rect, q * 0.3f, q * 0.3f, fill)
    }

    private fun ease(x: Float): Float = x * x * (3f - 2f * x)

    companion object {
        private const val STREAKS = 16
        private const val ROWS = 3
        private const val BARS = 7
        private const val SWITCH_MS = 280f
        private const val STILL_T = 0.62f
    }
}

/** Where the user is in the cards: one long mark for the card in front, dots for the others. */
@SuppressLint("ViewConstructor")
class StepDots(context: Context, private val sky: Sky, private val count: Int) : View(context) {
    var animated = true
    private var at = 0f
    private var target = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(step: Int, animate: Boolean) {
        target = step
        if (!animate || !animated) at = step.toFloat()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        if (at != target.toFloat()) {
            at += (target - at) * 0.22f
            if (abs(target - at) < 0.01f) at = target.toFloat()
            postInvalidateOnAnimation()
        }
        val dot = 8f * d
        val long = 28f * d
        val gap = 8f * d
        var x = 0f
        val cy = height / 2f
        for (i in 0 until count) {
            val on = (1f - abs(at - i)).coerceIn(0f, 1f)
            val w = dot + (long - dot) * on
            rect.set(x, cy - dot / 2f, x + w, cy + dot / 2f)
            paint.color = when {
                on > 0.5f -> sky.accent
                i < at -> Palette.withAlpha(sky.accent, 130)
                else -> Palette.withAlpha(sky.inkDim, 70)
            }
            canvas.drawRoundRect(rect, dot / 2f, dot / 2f, paint)
            x += w + gap
        }
    }
}

/** The download's bar: how much is there, with a light that runs along it while bytes arrive. */
@SuppressLint("ViewConstructor")
class DownloadBar(context: Context, private val sky: Sky) : View(context) {
    var animated = true
    var fraction = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }
    var running = false
        set(value) {
            field = value
            invalidate()
        }
    var failed = false
        set(value) {
            field = value
            invalidate()
        }
    private var shown = -1f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var sheen: LinearGradient? = null
    private val sheenAt = Matrix()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // The light that runs along the bar, eight bar-heights wide; it is moved, not rebuilt, for each frame.
        sheen = LinearGradient(0f, 0f, h * 8f, 0f, intArrayOf(0x00FFFFFF, 0x70FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val h = height.toFloat()
        val w = width.toFloat()
        if (shown < 0f || !animated) shown = fraction
        shown += (fraction - shown) * 0.15f
        val settling = abs(fraction - shown) > 0.0005f
        if (!settling) shown = fraction
        rect.set(0f, 0f, w, h)
        paint.shader = null
        paint.color = Palette.withAlpha(sky.inkDim, 46)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
        val end = (w * shown).coerceAtLeast(if (shown > 0f) h else 0f)
        if (end > 0f) {
            rect.set(0f, 0f, end, h)
            paint.color = if (failed) sky.warn else sky.accent
            canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
            if (running && animated) {
                val p = (SystemClock.uptimeMillis() % 1400L) / 1400f
                val x = -h * 4 + (end + h * 8) * p
                sheenAt.setTranslate(x - h * 4, 0f)
                sheen?.setLocalMatrix(sheenAt)
                paint.shader = sheen
                paint.color = 0xFFFFFFFF.toInt()
                canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
                paint.shader = null
            }
        }
        if (animated && isShown && (running || settling)) postInvalidateOnAnimation()
    }
}

/** The text and buttons of the setup cards. */
object Cards {
    fun dp(c: Context, v: Int): Int = Ui.dp(c, v)

    fun text(parent: LinearLayout, value: String, sp: Float, color: Int, bold: Boolean = false, top: Int = 0): TextView {
        val c = parent.context
        val v = TextView(c).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setLineSpacing(0f, 1.18f)
        }
        parent.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, top) })
        return v
    }

    /** "✓ granted" or "○ not yet", as a small pill. */
    fun status(parent: LinearLayout, sky: Sky, ok: Boolean, yes: String, no: String, top: Int = 18, optional: Boolean = false): TextView {
        val c = parent.context
        val v = TextView(c).apply {
            text = if (ok) "✓  $yes" else "○  $no"
            contentDescription = if (ok) yes else no
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            // Red is for what Freefall cannot work without; an optional part that is not there is just not there.
            setTextColor(if (ok) sky.ok else if (optional) sky.inkDim else sky.warn)
            setPadding(dp(c, 14), dp(c, 8), dp(c, 16), dp(c, 8))
            background = GradientDrawable().apply {
                cornerRadius = dp(c, 20).toFloat()
                setColor(sky.card)
                setStroke(dp(c, 1), sky.cardLine)
            }
        }
        parent.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, top) })
        return v
    }

    enum class Kind { FILLED, TONAL, GHOST }

    /** A rounded button; it gives a little under the finger. */
    @SuppressLint("ClickableViewAccessibility")
    fun button(c: Context, sky: Sky, label: String, kind: Kind, onClick: () -> Unit): TextView = TextView(c).apply {
        text = label
        contentDescription = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (kind == Kind.GHOST) 15f else 16f)
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        maxLines = 1
        setPadding(dp(c, 22), 0, dp(c, 22), 0)
        minWidth = dp(c, 96)
        isClickable = true
        isFocusable = true
        val radius = dp(c, 28).toFloat()
        when (kind) {
            Kind.FILLED -> {
                setTextColor(sky.onAccent)
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(lighter(sky.accent), sky.accent)).apply { cornerRadius = radius }
            }
            Kind.TONAL -> {
                setTextColor(sky.ink)
                background = GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(Palette.withAlpha(sky.accent, if (sky.dark) 80 else 50))
                    setStroke(dp(c, 1), Palette.withAlpha(sky.accent, 120))
                }
            }
            Kind.GHOST -> {
                setTextColor(sky.ink)
                background = GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(0)
                    setStroke(dp(c, 1), sky.cardLine)
                }
            }
        }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            false
        }
        setOnClickListener { onClick() }
    }

    fun add(parent: LinearLayout, button: TextView, top: Int = 16, wide: Boolean = true): TextView {
        val c = parent.context
        val w = if (wide) LinearLayout.LayoutParams.MATCH_PARENT else LinearLayout.LayoutParams.WRAP_CONTENT
        parent.addView(button, LinearLayout.LayoutParams(w, dp(c, 52)).apply { topMargin = dp(c, top) })
        return button
    }

    /** A soft panel on the sky, for the help that belongs to a card. */
    fun panel(parent: LinearLayout, sky: Sky, top: Int = 18): LinearLayout {
        val c = parent.context
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 16))
            background = GradientDrawable().apply {
                cornerRadius = dp(c, 20).toFloat()
                setColor(sky.card)
                setStroke(dp(c, 1), sky.cardLine)
            }
        }
        parent.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(c, top) })
        return card
    }

    private fun lighter(color: Int): Int {
        fun up(v: Int) = (v + (255 - v) * 0.22f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (up((color shr 16) and 0xFF) shl 16) or (up((color shr 8) and 0xFF) shl 8) or up(color and 0xFF)
    }
}
