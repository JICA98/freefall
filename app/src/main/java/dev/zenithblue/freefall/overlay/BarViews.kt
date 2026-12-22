package dev.zenithblue.freefall.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/** The small pictures on the bar's buttons, drawn in code so they follow the palette. */
class GlyphView(context: Context, var kind: Kind, var color: Int) : View(context) {
    enum class Kind { LOGO, STOP, SEND, MIC, CLOSE, PLAY }

    /** A filled disc behind the glyph, or 0 for none. */
    var disc: Int = 0

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val s = min(width, height) / 2f
        if (disc != 0) {
            paint.style = Paint.Style.FILL
            paint.color = disc
            canvas.drawCircle(cx, cy, s, paint)
        }
        paint.color = color
        val u = s * 0.42f
        when (kind) {
            Kind.LOGO -> {
                // A dot falling out of a ring: the agent's finger, which is also the app's mark.
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = s * 0.16f
                canvas.drawCircle(cx, cy, s * 0.62f, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy + s * 0.1f, s * 0.26f, paint)
            }
            Kind.STOP -> {
                paint.style = Paint.Style.FILL
                rect.set(cx - u * 0.8f, cy - u * 0.8f, cx + u * 0.8f, cy + u * 0.8f)
                canvas.drawRoundRect(rect, u * 0.2f, u * 0.2f, paint)
            }
            Kind.PLAY -> {
                paint.style = Paint.Style.FILL
                path.reset()
                path.moveTo(cx - u * 0.6f, cy - u)
                path.lineTo(cx + u, cy)
                path.lineTo(cx - u * 0.6f, cy + u)
                path.close()
                canvas.drawPath(path, paint)
            }
            Kind.SEND -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = s * 0.18f
                path.reset()
                path.moveTo(cx, cy + u)
                path.lineTo(cx, cy - u)
                path.moveTo(cx - u * 0.8f, cy - u * 0.2f)
                path.lineTo(cx, cy - u)
                path.lineTo(cx + u * 0.8f, cy - u * 0.2f)
                canvas.drawPath(path, paint)
            }
            Kind.MIC -> {
                paint.style = Paint.Style.FILL
                rect.set(cx - u * 0.42f, cy - u * 1.1f, cx + u * 0.42f, cy + u * 0.25f)
                canvas.drawRoundRect(rect, u * 0.42f, u * 0.42f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = s * 0.13f
                rect.set(cx - u * 0.85f, cy - u * 0.75f, cx + u * 0.85f, cy + u * 0.7f)
                canvas.drawArc(rect, 20f, 140f, false, paint)
                canvas.drawLine(cx, cy + u * 0.7f, cx, cy + u * 1.15f, paint)
            }
            Kind.CLOSE -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = s * 0.2f
                val d = u * 0.75f
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, paint)
                canvas.drawLine(cx + d, cy - d, cx - d, cy + d, paint)
            }
        }
    }
}

/**
 * The live waveform shown while the microphone is on (docs/08 §2). The level comes from
 * [level], which is the stub provider in this milestone: nothing is recorded yet.
 */
class WaveformView(context: Context, var color: Int, private val level: () -> Float) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val history = FloatArray(BARS)
    private var lastSample = 0L

    /** False when the user switched animations off: the bars stand still. */
    var animated = true

    override fun onDraw(canvas: Canvas) {
        val t = SystemClock.uptimeMillis()
        if (t - lastSample >= SAMPLE_MS) {
            System.arraycopy(history, 1, history, 0, BARS - 1)
            history[BARS - 1] = level().coerceIn(0f, 1f)
            lastSample = t
        }
        val gap = width / (BARS + 1f)
        paint.color = color
        paint.strokeWidth = gap * 0.5f
        val cy = height / 2f
        for (i in 0 until BARS) {
            val h = (0.12f + 0.88f * history[i]) * height * 0.42f
            val x = gap * (i + 1)
            canvas.drawLine(x, cy - h, x, cy + h, paint)
        }
        if (animated && isShown) postInvalidateDelayed(SAMPLE_MS)
    }

    companion object {
        const val BARS = 7
        const val SAMPLE_MS = 60L
    }
}

/** Stands in for the microphone until speech input exists: a level that looks like speech. */
class MicStub {
    fun level(): Float {
        val t = SystemClock.uptimeMillis() / 1000.0
        val v = 0.5 + 0.3 * sin(t * 7.1) + 0.2 * sin(t * 17.3 + 1.0)
        return abs(v * sin(t * 2.3)).toFloat().coerceIn(0f, 1f)
    }
}

/**
 * Freefall's mark at the left end of the bar, and what the agent is doing right now:
 *  - ready: a dot resting in a ring;
 *  - working: the dot falls through the ring, again and again;
 *  - listening: three bars that follow the voice;
 *  - paused: the ring turns amber around a pause sign;
 *  - stopped: ring and dot, greyed, the dot on the ground.
 * One state fades into the next. With animations switched off each state is a still picture.
 */
class OrbView(context: Context, var color: Int, private val level: () -> Float) : View(context) {
    enum class Mode { READY, WORKING, LISTENING, PAUSED, STOPPED }

    var dim: Int = color
    var amber: Int = color
    var animated = true
        set(value) {
            field = value
            invalidate()
        }
    var mode = Mode.READY
        set(value) {
            if (field == value) return
            from = field
            field = value
            changedAt = SystemClock.uptimeMillis()
            invalidate()
        }

    private var from = Mode.READY
    private var changedAt = 0L
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val k = if (animated) ((now - changedAt) / FADE_MS).coerceIn(0f, 1f) else 1f
        if (k < 1f) draw(canvas, from, now, 1f - k)
        draw(canvas, mode, now, k)
        val moving = mode == Mode.WORKING || mode == Mode.LISTENING || k < 1f
        if (animated && moving && isShown) postInvalidateOnAnimation()
    }

    private fun draw(canvas: Canvas, m: Mode, now: Long, alpha: Float) {
        if (alpha <= 0f) return
        val cx = width / 2f
        val cy = height / 2f
        val s = min(width, height) / 2f
        val ring = s * 0.68f
        val a = (alpha * 255).toInt()
        val tint = when (m) {
            Mode.PAUSED -> amber
            Mode.STOPPED -> dim
            else -> color
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = s * 0.15f
        when (m) {
            Mode.READY -> {
                paint.color = Palette.withAlpha(tint, a)
                canvas.drawCircle(cx, cy, ring, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy + s * 0.08f, s * 0.27f, paint)
            }
            Mode.WORKING -> {
                val p = if (animated) (now % FALL_MS) / FALL_MS.toFloat() else 0.5f
                // Slow at the top and fast through the ring, like anything that falls.
                val fall = p * p
                val y = if (animated) cy + (fall * 2.6f - 1.3f) * s else cy + s * 0.08f
                val near = (1f - abs(y - cy) / (s * 0.7f)).coerceIn(0f, 1f)
                val seen = if (animated) (p / 0.2f).coerceAtMost(1f) * ((1f - p) / 0.12f).coerceAtMost(1f) else 1f
                paint.color = Palette.withAlpha(tint, a)
                canvas.drawCircle(cx, cy, ring * (1f + 0.08f * near), paint)
                paint.style = Paint.Style.FILL
                if (animated) {
                    for (i in 1..3) {
                        paint.color = Palette.withAlpha(tint, (a * seen * (0.4f - i * 0.1f)).toInt())
                        canvas.drawCircle(cx, y - i * s * 0.26f * (0.3f + fall), s * (0.24f - i * 0.04f), paint)
                    }
                }
                paint.color = Palette.withAlpha(tint, (a * seen).toInt())
                canvas.drawCircle(cx, y, s * 0.27f, paint)
            }
            Mode.LISTENING -> {
                paint.color = Palette.withAlpha(tint, a * 110 / 255)
                canvas.drawCircle(cx, cy, ring, paint)
                paint.color = Palette.withAlpha(tint, a)
                paint.strokeWidth = s * 0.17f
                val v = if (animated) level().coerceIn(0f, 1f) else 0.5f
                val t = now / 1000f
                for (i in -1..1) {
                    val wobble = if (animated) 0.6f + 0.4f * sin(t * 9f + i * 1.7f) else 1f
                    val hgt = s * (0.1f + (if (i == 0) 0.34f else 0.22f) * v * wobble)
                    canvas.drawLine(cx + i * s * 0.3f, cy - hgt, cx + i * s * 0.3f, cy + hgt, paint)
                }
            }
            Mode.PAUSED -> {
                paint.color = Palette.withAlpha(tint, a)
                canvas.drawCircle(cx, cy, ring, paint)
                paint.strokeWidth = s * 0.17f
                canvas.drawLine(cx - s * 0.17f, cy - s * 0.22f, cx - s * 0.17f, cy + s * 0.22f, paint)
                canvas.drawLine(cx + s * 0.17f, cy - s * 0.22f, cx + s * 0.17f, cy + s * 0.22f, paint)
            }
            Mode.STOPPED -> {
                paint.color = Palette.withAlpha(tint, a)
                canvas.drawCircle(cx, cy, ring, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy + s * 0.26f, s * 0.2f, paint)
            }
        }
    }

    companion object {
        const val FALL_MS = 1000L
        const val FADE_MS = 200f
    }
}

/** The ring on the review sheet that empties while the countdown runs, with the seconds inside. */
class CountdownRingView(context: Context, var color: Int, var track: Int, var textColor: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()
    private var endsAt = 0L
    private var totalMs = 1L

    /** Called for every frame with the milliseconds that are left. */
    var onTick: ((Long) -> Unit)? = null

    fun start(ms: Long) {
        totalMs = ms.coerceAtLeast(1)
        endsAt = SystemClock.elapsedRealtime() + ms
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val left = (endsAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        onTick?.invoke(left)
        val s = min(width, height).toFloat()
        val w = s * 0.1f
        rect.set(w, w, s - w, s - w)
        paint.strokeWidth = w
        paint.color = track
        canvas.drawArc(rect, 0f, 360f, false, paint)
        paint.color = color
        canvas.drawArc(rect, -90f, 360f * left / totalMs, false, paint)
        text.color = textColor
        text.textSize = s * 0.4f
        val secs = ((left + 999) / 1000).toString()
        canvas.drawText(secs, s / 2f, s / 2f - (text.ascent() + text.descent()) / 2f, text)
        if (left > 0 && isShown) postInvalidateOnAnimation()
    }
}
