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

/** The thin line along the bar's bottom edge that moves while the agent works. */
class ShimmerView(context: Context, var color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    var animated = true

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val seg = w * 0.3f
        val phase = if (animated) (SystemClock.uptimeMillis() % PERIOD_MS).toFloat() / PERIOD_MS else 0.35f
        val x = -seg + (w + seg) * phase
        paint.color = Palette.withAlpha(color, 60)
        canvas.drawRect(0f, 0f, w, height.toFloat(), paint)
        paint.color = color
        canvas.drawRect(x.coerceAtLeast(0f), 0f, (x + seg).coerceAtMost(w), height.toFloat(), paint)
        if (animated && isShown) postInvalidateOnAnimation()
    }

    companion object {
        const val PERIOD_MS = 1200L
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
