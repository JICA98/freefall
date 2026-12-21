package dev.zenithblue.freefall.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import dev.zenithblue.freefall.act.KeyName
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The full-screen surface that can never be touched: the agent's finger (docs/08 §3), the
 * drawings of guide mode (§4), the highlight box and the outline of a target that waits for
 * review. Coordinates are screen pixels. Main thread only.
 *
 * It animates by asking for the next frame only while something moves; an idle screen costs
 * no drawing at all.
 */
class OverlayView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private var palette = Palette(context, "system", 92)

    /** 0 when the user switched animations off: everything jumps and nothing moves. */
    var animationScale = 1f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT }
    private val path = Path()
    private val rect = RectF()
    private val origin = IntArray(2)

    // ---- the finger --------------------------------------------------------------------

    private var fingerX = -1f
    private var fingerY = -1f
    private var fromX = 0f
    private var fromY = 0f
    private var moveStart = 0L
    private var moveMs = 0L
    private var effect: FingerEffect = FingerEffect.None
    private var effectStart = 0L
    private var lastActive = 0L
    private var fingerShown = false

    /** The user took over: the dot turns grey and stays where it was. */
    private var takenOver = false

    private var chipIcon: Drawable? = null
    private var chipText = ""
    private var chipUntil = 0L

    /** Where the app chip goes: just under the bar. */
    var chipTop = 0f

    // ---- boxes -------------------------------------------------------------------------

    private var highlight: RectF? = null
    private var highlightUntil = 0L
    private var review: RectF? = null

    // ---- drawings ----------------------------------------------------------------------

    private class Shown(var placed: Placed, var since: Long, var goneAt: Long = 0L)

    private val drawings = LinkedHashMap<String, Shown>()

    init {
        // Out of the accessibility tree: drawing must never show up in a state or trigger a rebuild.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun setPalette(p: Palette) {
        palette = p
        invalidate()
    }

    private fun now() = SystemClock.uptimeMillis()

    /**
     * True when the user switched animations off (docs/08 §9): nothing travels or grows, but
     * every effect is still shown for its usual time, so the user sees what was done.
     */
    private val still: Boolean get() = animationScale <= 0f

    private fun scaled(ms: Long): Long = if (still) ms else (ms * animationScale).toLong()

    /** The finger travels to the action's target in [travelMs] and then shows what it does there. */
    fun play(e: FingerEffect, travelMs: Long, icon: Drawable? = null) {
        val t = now()
        takenOver = false
        when (e) {
            is FingerEffect.Tap -> moveTo(e.x, e.y, travelMs, t)
            is FingerEffect.LongPress -> moveTo(e.x, e.y, travelMs, t)
            is FingerEffect.Swipe -> moveTo(e.x1, e.y1, travelMs, t)
            is FingerEffect.Type -> moveTo((e.left + e.right) / 2f, (e.top + e.bottom) / 2f, travelMs, t)
            is FingerEffect.OpenApp -> {
                chipIcon = icon
                chipText = e.label
                chipUntil = t + CHIP_MS
            }
            is FingerEffect.Key, FingerEffect.None -> Unit
        }
        effect = e
        effectStart = if (still) t else t + scaled(travelMs)
        lastActive = effectStart + scaled(effectMs(e))
        invalidate()
    }

    /** The dot's resting place after an action, as the dispatcher reports it. */
    fun settle(x: Float, y: Float) {
        if (effect is FingerEffect.Swipe && now() < effectStart + scaled(effectMs(effect))) return
        if (!fingerShown) {
            fingerX = x
            fingerY = y
            fingerShown = true
            moveMs = 0
            lastActive = max(lastActive, now())
        }
        invalidate()
    }

    fun setTakenOver(on: Boolean) {
        if (takenOver == on) return
        takenOver = on
        if (on) effect = FingerEffect.None
        invalidate()
    }

    private fun moveTo(x: Float, y: Float, travelMs: Long, t: Long) {
        if (!fingerShown || fingerX < 0f) {
            // First appearance: no trip across the screen from nowhere.
            fromX = x
            fromY = y
            moveMs = 0
        } else {
            fromX = fingerX
            fromY = fingerY
            moveMs = if (still) 0L else scaled(travelMs)
        }
        fingerX = x
        fingerY = y
        moveStart = t
        fingerShown = true
    }

    private fun effectMs(e: FingerEffect): Long = when (e) {
        is FingerEffect.Tap -> RIPPLE_MS
        is FingerEffect.LongPress -> e.ms
        is FingerEffect.Swipe -> max(e.ms, 150L) + TRAIL_FADE_MS
        is FingerEffect.Type -> TYPE_MS
        is FingerEffect.Key -> KEY_MS
        is FingerEffect.OpenApp -> CHIP_MS
        FingerEffect.None -> 0L
    }

    fun showHighlight(left: Float, top: Float, right: Float, bottom: Float, ms: Long) {
        highlight = RectF(left, top, right, bottom)
        highlightUntil = now() + ms
        invalidate()
    }

    /** The element a risky action is about to press, outlined while the review sheet is up. */
    fun showReview(r: RectF?) {
        review = r
        invalidate()
    }

    /** Replaces what is drawn for these ids; ids that are new fade in. */
    fun setDrawings(placed: List<Placed>) {
        val t = now()
        for (p in placed) {
            val shown = drawings[p.item.did]
            if (shown == null) drawings[p.item.did] = Shown(p, t) else {
                shown.placed = p
                shown.goneAt = 0L
            }
        }
        invalidate()
    }

    /** Fades a drawing out and forgets it. */
    fun removeDrawing(did: String) {
        drawings[did]?.let { if (it.goneAt == 0L) it.goneAt = now() }
        invalidate()
    }

    fun clearDrawings() {
        val t = now()
        for (s in drawings.values) if (s.goneAt == 0L) s.goneAt = t
        invalidate()
    }

    val drawingCount: Int get() = drawings.values.count { it.goneAt == 0L }

    override fun onDraw(canvas: Canvas) {
        val t = now()
        var again = false
        getLocationOnScreen(origin)
        canvas.save()
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())

        review?.let { box(canvas, it, palette.amber) }
        highlight?.let {
            if (t < highlightUntil) {
                box(canvas, it, palette.amber)
                again = true
            } else {
                highlight = null
            }
        }

        val it = drawings.values.iterator()
        while (it.hasNext()) {
            val s = it.next()
            val alpha = when {
                still -> if (s.goneAt != 0L) 0f else 1f
                s.goneAt != 0L -> 1f - progress(t, s.goneAt, FADE_MS)
                else -> progress(t, s.since, FADE_MS)
            }
            if (s.goneAt != 0L && alpha <= 0f) {
                it.remove()
                continue
            }
            if (alpha < 1f || (s.placed.item.kind == DrawKind.POINTER && !still)) again = true
            drawing(canvas, s.placed, alpha, t)
        }

        if (finger(canvas, t)) again = true
        if (chip(canvas, t)) again = true
        canvas.restore()
        if (again) postInvalidateOnAnimation()
    }

    /** How far a span of [ms] that began at [start] has run, 0 to 1. */
    private fun progress(t: Long, start: Long, ms: Long): Float {
        val d = scaled(ms)
        if (d <= 0L) return 1f
        return ((t - start).toFloat() / d).coerceIn(0f, 1f)
    }

    private fun ease(p: Float): Float = p * p * (3f - 2f * p)

    private fun box(canvas: Canvas, r: RectF, color: Int) {
        val radius = 8f * density
        stroke.color = palette.drawingOutline
        stroke.strokeWidth = 5f * density
        canvas.drawRoundRect(r, radius, radius, stroke)
        stroke.color = color
        stroke.strokeWidth = 3f * density
        canvas.drawRoundRect(r, radius, radius, stroke)
    }

    // ---- the finger --------------------------------------------------------------------

    /** Returns true while something of the finger still moves or fades. */
    private fun finger(canvas: Canvas, t: Long): Boolean {
        var again = false
        val e = effect
        val started = t >= effectStart
        if (e != FingerEffect.None && !started) again = true

        // What needs no dot: the outline of a field that is typed into, and the key glyph.
        if (e is FingerEffect.Type && started) {
            if (progress(t, effectStart, TYPE_MS) < 1f) {
                rect.set(e.left, e.top, e.right, e.bottom)
                box(canvas, rect, palette.accent)
                label(canvas, "typing…", (e.left + e.right) / 2f, (e.top - 18f * density).coerceAtLeast(40f * density), 1f)
                again = true
            }
        }
        if (e is FingerEffect.Key && started) {
            val p = progress(t, effectStart, KEY_MS)
            if (p < 1f) {
                keyGlyph(canvas, e.key, if (still) 1f else 1f - p * p)
                again = true
            }
        }
        if (!fingerShown || fingerX < 0f) return again

        // Where the dot is: on its way to the target, then along a swipe.
        var x = fingerX
        var y = fingerY
        val mp = if (moveMs <= 0L) 1f else ((t - moveStart).toFloat() / moveMs).coerceIn(0f, 1f)
        if (mp < 1f) {
            val k = ease(mp)
            x = fromX + (fingerX - fromX) * k
            y = fromY + (fingerY - fromY) * k
            again = true
        }
        var busy = mp < 1f || (e != FingerEffect.None && !started)
        if (e is FingerEffect.Swipe && started) {
            val travel = max(e.ms, 150L)
            val sp = if (still) 1f else progress(t, effectStart, travel)
            x = e.x1 + (e.x2 - e.x1) * sp
            y = e.y1 + (e.y2 - e.y1) * sp
            // The trail: from the start to where the finger is, fading once it has arrived.
            val fade = when {
                still -> if (t < effectStart + travel + TRAIL_FADE_MS) 1f else 0f
                sp < 1f -> 1f
                else -> 1f - progress(t, effectStart + scaled(travel), TRAIL_FADE_MS)
            }
            if (fade > 0f) {
                stroke.strokeWidth = 10f * density
                stroke.color = Palette.withAlpha(palette.accent, (110 * fade).toInt())
                canvas.drawLine(e.x1, e.y1, x, y, stroke)
                again = true
                busy = true
            }
            if (sp >= 1f) {
                // From now on the dot rests where the swipe ended.
                fingerX = e.x2
                fingerY = e.y2
                moveMs = 0
            }
        }

        val r = DOT_RADIUS * density
        if (e is FingerEffect.Tap && started) {
            val p = progress(t, effectStart, RIPPLE_MS)
            if (p < 1f) {
                stroke.strokeWidth = 3f * density
                stroke.color = Palette.withAlpha(palette.accent, if (still) 200 else (200 * (1f - p)).toInt())
                canvas.drawCircle(x, y, r + (RIPPLE_RADIUS * density - r) * (if (still) 0.6f else ease(p)), stroke)
                again = true
                busy = true
            }
        }
        if (e is FingerEffect.LongPress && started) {
            val p = progress(t, effectStart, e.ms)
            if (p < 1f) {
                stroke.strokeWidth = 4f * density
                stroke.color = Palette.withAlpha(palette.accent, 230)
                val rr = r + 8f * density
                rect.set(x - rr, y - rr, x + rr, y + rr)
                canvas.drawArc(rect, -90f, if (still) 360f else 360f * p, false, stroke)
                again = true
                busy = true
            }
        }

        // After two idle seconds the dot fades out. A grey dot left by a takeover stays.
        var alpha = 1f
        if (!takenOver && !busy) {
            val idle = t - max(lastActive, moveStart + moveMs)
            if (idle >= IDLE_MS + FADE_MS) {
                fingerShown = false
                return again
            }
            if (idle >= IDLE_MS) {
                alpha = if (still) 1f else 1f - (idle - IDLE_MS).toFloat() / FADE_MS
                again = true
            } else if (!again) {
                // Nothing moves until the fade starts: ask for one frame then, not for every frame.
                postInvalidateDelayed(IDLE_MS - idle + 1)
            }
        }
        dot(canvas, x, y, alpha, takenOver)
        return again
    }

    private fun dot(canvas: Canvas, x: Float, y: Float, alpha: Float, grey: Boolean) {
        val r = DOT_RADIUS * density
        val base = if (grey) 0xFF9E9E9E.toInt() else palette.accent
        fill.color = Palette.withAlpha(palette.drawingOutline, (120 * alpha).toInt())
        canvas.drawCircle(x, y, r + 1.5f * density, fill)
        fill.color = Palette.withAlpha(base, (204 * alpha).toInt())
        canvas.drawCircle(x, y, r, fill)
        stroke.strokeWidth = 2f * density
        stroke.color = Palette.withAlpha(0xFFFFFFFF.toInt(), (255 * alpha).toInt())
        canvas.drawCircle(x, y, r, stroke)
    }

    /** Back and home: a small glyph just above the navigation bar, where the gesture would start. */
    private fun keyGlyph(canvas: Canvas, key: KeyName, alpha: Float) {
        val cx = if (key == KeyName.BACK) width * 0.12f else width / 2f
        val cy = origin[1] + height - 72f * density
        val r = 22f * density
        fill.color = Palette.withAlpha(palette.drawingOutline, (190 * alpha).toInt())
        canvas.drawCircle(cx, cy, r, fill)
        stroke.color = Palette.withAlpha(0xFFFFFFFF.toInt(), (255 * alpha).toInt())
        stroke.strokeWidth = 3f * density
        val s = 8f * density
        path.reset()
        when (key) {
            KeyName.BACK -> {
                path.moveTo(cx + s * 0.5f, cy - s)
                path.lineTo(cx - s * 0.6f, cy)
                path.lineTo(cx + s * 0.5f, cy + s)
            }
            KeyName.HOME -> {
                path.moveTo(cx - s, cy + s * 0.2f)
                path.lineTo(cx, cy - s)
                path.lineTo(cx + s, cy + s * 0.2f)
                path.moveTo(cx - s * 0.65f, cy)
                path.lineTo(cx - s * 0.65f, cy + s)
                path.lineTo(cx + s * 0.65f, cy + s)
                path.lineTo(cx + s * 0.65f, cy)
            }
            KeyName.RECENTS -> path.addRect(cx - s * 0.8f, cy - s * 0.8f, cx + s * 0.8f, cy + s * 0.8f, Path.Direction.CW)
            KeyName.ENTER -> {
                path.moveTo(cx + s, cy - s)
                path.lineTo(cx + s, cy + s * 0.3f)
                path.lineTo(cx - s, cy + s * 0.3f)
                path.moveTo(cx - s * 0.3f, cy - s * 0.4f)
                path.lineTo(cx - s, cy + s * 0.3f)
                path.lineTo(cx - s * 0.3f, cy + s)
            }
            KeyName.NOTIFICATIONS, KeyName.QUICK_SETTINGS -> {
                path.moveTo(cx - s, cy - s * 0.4f)
                path.lineTo(cx, cy + s * 0.6f)
                path.lineTo(cx + s, cy - s * 0.4f)
            }
        }
        canvas.drawPath(path, stroke)
    }

    /** "Opening Settings": the app's icon and name on a chip under the bar. */
    private fun chip(canvas: Canvas, t: Long): Boolean {
        if (chipText.isEmpty() || t >= chipUntil) return false
        val left = chipUntil - t
        val alpha = if (still) 1f else min(1f, left / (FADE_MS * animationScale))
        text.textSize = 14f * density
        text.typeface = Typeface.DEFAULT_BOLD
        val label = TextUtils.ellipsize(chipText, text, 220f * density, TextUtils.TruncateAt.END).toString()
        val tw = text.measureText(label)
        val icon = 24f * density
        val pad = 10f * density
        val w = pad + (if (chipIcon != null) icon + pad * 0.8f else 0f) + tw + pad * 1.4f
        val h = 40f * density
        val l = (width - w) / 2f
        val top = max(chipTop, 8f * density) + 8f * density
        rect.set(l, top, l + w, top + h)
        fill.color = Palette.withAlpha(palette.surface or 0xFF000000.toInt(), (240 * alpha).toInt())
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        stroke.strokeWidth = density
        stroke.color = Palette.withAlpha(palette.outline, (255 * alpha * 0.4f).toInt())
        canvas.drawRoundRect(rect, h / 2f, h / 2f, stroke)
        var x = l + pad
        chipIcon?.let {
            it.setBounds(x.toInt(), (top + (h - icon) / 2f).toInt(), (x + icon).toInt(), (top + (h + icon) / 2f).toInt())
            it.alpha = (255 * alpha).toInt()
            it.draw(canvas)
            x += icon + pad * 0.8f
        }
        text.color = Palette.withAlpha(palette.onSurface, (255 * alpha).toInt())
        canvas.drawText(label, x, top + h / 2f - (text.ascent() + text.descent()) / 2f, text)
        return true
    }

    // ---- drawings ----------------------------------------------------------------------

    private fun drawing(canvas: Canvas, p: Placed, alpha: Float, t: Long) {
        val a = (255 * alpha).toInt()
        val outline = Palette.withAlpha(palette.drawingOutline, (204 * alpha).toInt())
        val accent = Palette.withAlpha(palette.accent, a)
        when (p.item.kind) {
            DrawKind.CIRCLE -> {
                rect.set(p.left, p.top, p.right, p.bottom)
                val radius = min(min(rect.width(), rect.height()) / 2f, 28f * density)
                // A soft glow, a dark outline, then the stroke itself.
                stroke.color = Palette.withAlpha(palette.accent, (60 * alpha).toInt())
                stroke.strokeWidth = 9f * density
                canvas.drawRoundRect(rect, radius, radius, stroke)
                stroke.color = outline
                stroke.strokeWidth = 5f * density
                canvas.drawRoundRect(rect, radius, radius, stroke)
                stroke.color = accent
                stroke.strokeWidth = 3f * density
                canvas.drawRoundRect(rect, radius, radius, stroke)
                if (p.item.text.isNotEmpty()) {
                    val below = p.top < 60f * density
                    label(canvas, p.item.text, (p.left + p.right) / 2f, if (below) p.bottom + 22f * density else p.top - 16f * density, alpha)
                }
            }
            DrawKind.POINTER -> {
                val cx = (p.left + p.right) / 2f
                val cy = (p.top + p.bottom) / 2f
                val phase = if (still) 0.5f else ((t % PULSE_MS).toFloat() / PULSE_MS)
                val grow = (sin(phase * Math.PI).toFloat())
                stroke.strokeWidth = 3f * density
                stroke.color = Palette.withAlpha(palette.accent, (a * (0.9f - 0.6f * grow)).toInt())
                canvas.drawCircle(cx, cy, (DOT_RADIUS + 4f + 12f * grow) * density, stroke)
                dot(canvas, cx, cy, alpha, false)
            }
            DrawKind.ARROW -> {
                val q = p.points
                if (q.size < 6) return
                path.reset()
                path.moveTo(q[0], q[1])
                path.quadTo(q[2], q[3], q[4], q[5])
                // The head, along the direction in which the curve arrives.
                val dx = q[4] - q[2]
                val dy = q[5] - q[3]
                val len = max(1f, kotlin.math.hypot(dx, dy))
                val ux = dx / len
                val uy = dy / len
                val head = 14f * density
                path.moveTo(q[4] - ux * head - uy * head * 0.6f, q[5] - uy * head + ux * head * 0.6f)
                path.lineTo(q[4], q[5])
                path.lineTo(q[4] - ux * head + uy * head * 0.6f, q[5] - uy * head - ux * head * 0.6f)
                stroke.color = outline
                stroke.strokeWidth = 6f * density
                canvas.drawPath(path, stroke)
                stroke.color = accent
                stroke.strokeWidth = 4f * density
                canvas.drawPath(path, stroke)
            }
            DrawKind.PATH -> {
                val q = p.points
                if (q.size < 4) return
                path.reset()
                path.moveTo(q[0], q[1])
                var i = 2
                while (i < q.size) {
                    path.lineTo(q[i], q[i + 1])
                    i += 2
                }
                if (p.item.closed) path.close()
                stroke.color = outline
                stroke.strokeWidth = 6f * density
                canvas.drawPath(path, stroke)
                stroke.color = accent
                stroke.strokeWidth = 4f * density
                canvas.drawPath(path, stroke)
            }
            DrawKind.NOTE -> {
                rect.set(p.left, p.top, p.right, p.bottom)
                val radius = 12f * density
                // Opaque: a note is read, and what is under it would show through the words.
                fill.color = Palette.withAlpha(palette.surface or 0xFF000000.toInt(), (255 * alpha).toInt())
                canvas.drawRoundRect(rect, radius, radius, fill)
                stroke.color = outline
                stroke.strokeWidth = density
                canvas.drawRoundRect(rect, radius, radius, stroke)
                // An accent edge on the left marks it as the agent's note.
                fill.color = accent
                canvas.drawRoundRect(p.left, p.top + radius, p.left + 3f * density, p.bottom - radius, 2f * density, 2f * density, fill)
                text.textSize = 14f * density
                text.typeface = Typeface.DEFAULT
                text.color = Palette.withAlpha(palette.onSurface, a)
                val pad = Drawings.NOTE_PAD * density
                // Room on the left for the close button, which sits on the note's corner.
                val w = (rect.width() - 2 * pad).toInt().coerceAtLeast(1)
                val layout = StaticLayout.Builder.obtain(p.item.text, 0, p.item.text.length, text, w)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setMaxLines(3)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build()
                canvas.save()
                canvas.translate(p.left + pad, p.top + (rect.height() - layout.height) / 2f)
                layout.draw(canvas)
                canvas.restore()
            }
        }
    }

    /** A short caption on a dark pill, centred on ([cx], [cy]). */
    private fun label(canvas: Canvas, s: String, cx: Float, cy: Float, alpha: Float) {
        text.textSize = 13f * density
        text.typeface = Typeface.DEFAULT_BOLD
        val shown = TextUtils.ellipsize(s, text, width * 0.7f, TextUtils.TruncateAt.END).toString()
        val tw = text.measureText(shown)
        val padX = 10f * density
        val h = 26f * density
        val l = (cx - tw / 2f - padX).coerceIn(4f * density, max(4f * density, width - tw - 2 * padX - 4f * density))
        rect.set(l, cy - h / 2f, l + tw + 2 * padX, cy + h / 2f)
        fill.color = Palette.withAlpha(palette.drawingOutline, (230 * alpha).toInt())
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        text.color = Palette.withAlpha(0xFFFFFFFF.toInt(), (255 * alpha).toInt())
        canvas.drawText(shown, l + padX, cy - (text.ascent() + text.descent()) / 2f, text)
    }

    companion object {
        /** dp. The dot is 28 dp across (docs/08 §3). */
        const val DOT_RADIUS = 14f
        const val RIPPLE_RADIUS = 34f
        const val RIPPLE_MS = 250L
        const val TRAIL_FADE_MS = 250L
        const val TYPE_MS = 900L
        const val KEY_MS = 600L
        const val CHIP_MS = 1500L
        const val IDLE_MS = 2000L
        const val FADE_MS = 200L
        const val PULSE_MS = 1200L
    }
}
