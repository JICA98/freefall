package dev.zenithblue.freefall.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Full-screen, never touchable drawing surface: a pointer dot at the last action target and
 * a highlight box. Coordinates are screen pixels. Main thread only.
 */
class OverlayView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC2979FF.toInt() }
    private val dotRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFC400.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val origin = IntArray(2)
    private var dotX = 0f
    private var dotY = 0f
    private var dotVisible = false
    private var rect: RectF? = null
    private val hideDot = Runnable {
        dotVisible = false
        invalidate()
    }
    private val hideBox = Runnable {
        rect = null
        invalidate()
    }

    init {
        // Keep this view out of the accessibility tree so drawing never triggers a rebuild.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun showPointer(xPx: Float, yPx: Float, ms: Long = POINTER_MS) {
        dotX = xPx
        dotY = yPx
        dotVisible = true
        removeCallbacks(hideDot)
        postDelayed(hideDot, ms)
        invalidate()
    }

    fun showHighlight(left: Float, top: Float, right: Float, bottom: Float, ms: Long) {
        rect = RectF(left, top, right, bottom)
        removeCallbacks(hideBox)
        postDelayed(hideBox, ms)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!dotVisible && rect == null) return
        getLocationOnScreen(origin)
        canvas.save()
        canvas.translate(-origin[0].toFloat(), -origin[1].toFloat())
        rect?.let { canvas.drawRoundRect(it, 6f * density, 6f * density, box) }
        if (dotVisible) {
            canvas.drawCircle(dotX, dotY, 10f * density, dotFill)
            canvas.drawCircle(dotX, dotY, 10f * density, dotRing)
        }
        canvas.restore()
    }

    companion object {
        const val POINTER_MS = 400L
    }
}
