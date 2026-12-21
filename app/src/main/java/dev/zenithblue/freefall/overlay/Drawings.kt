package dev.zenithblue.freefall.overlay

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** A point in 0–1000 screen units, like every coordinate of the protocol. */
data class Pt(val x: Int, val y: Int)

enum class DrawKind(val wire: String) {
    CIRCLE("circle"), ARROW("arrow"), NOTE("note"), POINTER("pointer"), PATH("path")
}

/**
 * One item of a `draw` message (docs/08 §4). [target] is an element id of a state; when it is
 * set the drawing follows that element. [at] is a fixed place. An arrow runs from [from] to
 * its target or to [at].
 */
data class DrawItem(
    val did: String,
    val kind: DrawKind,
    val target: String? = null,
    val at: Pt? = null,
    val from: Pt? = null,
    val text: String = "",
    val pts: List<Pt> = emptyList(),
    val closed: Boolean = false,
    /** Hides itself after this many ms; 0 = stays until cleared. */
    val ms: Int = 0,
)

/** Where a drawing is on screen right now, in pixels. */
class Placed(
    val item: DrawItem,
    /** The box the drawing covers: the circle, the note card, the path's bounds. */
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** Arrow: start, control point and end of its curve. Path: its points. Otherwise empty. */
    val points: FloatArray = FloatArray(0),
    /** Centre of the 24 dp close button, at the drawing's upper-left corner, kept on screen. */
    val closeX: Float,
    val closeY: Float,
)

/** Pure geometry of the drawings. Unit tested; the view only paints what this returns. */
object Drawings {
    const val MAX_ITEMS = 20
    const val MAX_TEXT = 120
    const val MAX_POINTS = 200
    const val MAX_MS = 600_000

    /** dp */
    const val CIRCLE_PAD = 8f
    const val CLOSE_SIZE = 24f
    const val NOTE_WIDTH = 220f
    const val NOTE_LINE = 20f
    const val NOTE_PAD = 12f
    const val POINTER_RADIUS = 22f

    /** A circle keeps this far from the screen's edges, in dp. */
    const val EDGE_MARGIN = 4f

    /**
     * @param bounds the element's box in 0–1000 units for an id of the latest state, or null
     *   when that state has no such element
     * @return null when the drawing's target is not on screen
     */
    fun place(item: DrawItem, bounds: (String) -> IntArray?, w: Int, h: Int, density: Float): Placed? {
        fun px(p: Pt) = floatArrayOf(p.x * w / 1000f, p.y * h / 1000f)
        val box: FloatArray? = item.target?.let { id ->
            val b = bounds(id) ?: return null
            floatArrayOf(b[0] * w / 1000f, b[1] * h / 1000f, b[2] * w / 1000f, b[3] * h / 1000f)
        }
        val pad = CIRCLE_PAD * density
        return when (item.kind) {
            DrawKind.CIRCLE -> {
                val b = box ?: item.at?.let { p -> px(p).let { floatArrayOf(it[0] - 3 * pad, it[1] - 3 * pad, it[0] + 3 * pad, it[1] + 3 * pad) } }
                    ?: return null
                // A row as wide as the screen would get an outline that runs off both sides.
                val m = EDGE_MARGIN * density
                placed(
                    item,
                    max(b[0] - pad, m), max(b[1] - pad, m), min(b[2] + pad, w - m), min(b[3] + pad, h - m),
                    w, h, density,
                )
            }
            DrawKind.POINTER -> {
                val c = box?.let { floatArrayOf((it[0] + it[2]) / 2f, (it[1] + it[3]) / 2f) } ?: item.at?.let { px(it) } ?: return null
                val r = POINTER_RADIUS * density
                placed(item, c[0] - r, c[1] - r, c[0] + r, c[1] + r, w, h, density)
            }
            DrawKind.NOTE -> {
                val lines = noteLines(item.text)
                val nw = min(NOTE_WIDTH * density, w * 0.8f)
                val nh = (lines * NOTE_LINE + 2 * NOTE_PAD) * density
                // Anchored to an element: under it, or above it when there is no room below.
                var left = item.at?.let { px(it)[0] } ?: box?.let { it[0] } ?: return null
                var top = item.at?.let { px(it)[1] } ?: box!!.let { if (it[3] + pad + nh <= h) it[3] + pad else it[1] - pad - nh }
                left = left.coerceIn(0f, max(0f, w - nw))
                top = top.coerceIn(0f, max(0f, h - nh))
                placed(item, left, top, left + nw, top + nh, w, h, density)
            }
            DrawKind.ARROW -> {
                val end = box?.let { nearestEdgePoint(it, item.from?.let { f -> px(f) }) } ?: item.at?.let { px(it) } ?: return null
                val start = item.from?.let { px(it) } ?: floatArrayOf(
                    // No start given: come in from the side of the screen that has more room.
                    if (end[0] > w / 2f) end[0] - w * 0.25f else end[0] + w * 0.25f,
                    if (end[1] > h / 2f) end[1] - h * 0.12f else end[1] + h * 0.12f,
                )
                // A gentle curve: the control point sits off the middle of the line.
                val mx = (start[0] + end[0]) / 2f
                val my = (start[1] + end[1]) / 2f
                val len = hypot(end[0] - start[0], end[1] - start[1])
                val nx = if (len > 0f) -(end[1] - start[1]) / len else 0f
                val ny = if (len > 0f) (end[0] - start[0]) / len else 0f
                val cx = mx + nx * len * 0.18f
                val cy = my + ny * len * 0.18f
                placed(
                    item, min(start[0], end[0]), min(start[1], end[1]), max(start[0], end[0]), max(start[1], end[1]), w, h, density,
                    floatArrayOf(start[0], start[1], cx, cy, end[0], end[1]),
                    // The close button sits at the arrow's tail, not on what it points at.
                    closeAt = start,
                )
            }
            DrawKind.PATH -> {
                if (item.pts.size < 2) return null
                val pts = FloatArray(item.pts.size * 2)
                var l = Float.MAX_VALUE
                var t = Float.MAX_VALUE
                var r = -Float.MAX_VALUE
                var b = -Float.MAX_VALUE
                item.pts.forEachIndexed { i, p ->
                    val q = px(p)
                    pts[2 * i] = q[0]
                    pts[2 * i + 1] = q[1]
                    l = min(l, q[0]); t = min(t, q[1]); r = max(r, q[0]); b = max(b, q[1])
                }
                placed(item, l, t, r, b, w, h, density, pts)
            }
        }
    }

    /** A note shows at most three lines of about 28 characters. */
    fun noteLines(text: String): Int = ((text.length + 27) / 28).coerceIn(1, 3)

    private fun placed(
        item: DrawItem, l: Float, t: Float, r: Float, b: Float, w: Int, h: Int, density: Float,
        points: FloatArray = FloatArray(0), closeAt: FloatArray? = null,
    ): Placed {
        val half = CLOSE_SIZE * density / 2f
        val cx = (closeAt?.get(0) ?: l).coerceIn(half, max(half, w - half))
        val cy = (closeAt?.get(1) ?: t).coerceIn(half, max(half, h - half))
        return Placed(item, l, t, r, b, points, cx, cy)
    }

    /** The point on the edge of [box] that faces [from]; the middle of its top edge when there is no start. */
    private fun nearestEdgePoint(box: FloatArray, from: FloatArray?): FloatArray {
        val cx = (box[0] + box[2]) / 2f
        val cy = (box[1] + box[3]) / 2f
        if (from == null) return floatArrayOf(cx, box[1])
        return floatArrayOf(from[0].coerceIn(box[0], box[2]), from[1].coerceIn(box[1], box[3])).let {
            // A start inside the box: point at its centre.
            if (it[0] == from[0] && it[1] == from[1]) floatArrayOf(cx, cy) else it
        }
    }
}
