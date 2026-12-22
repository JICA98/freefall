package dev.zenithblue.freefall.overlay

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Where the bar's panel is on the screen, in pixels. The bar is a small pill when collapsed
 * and a wide panel when expanded; it moves between the two, and between its places on the
 * screen, by going through the boxes in between.
 */
data class Box(val left: Int, val top: Int, val width: Int, val height: Int) {
    val right: Int get() = left + width
    val bottom: Int get() = top + height

    /** The smallest box that holds both: the bar's window while the panel moves from one to the other. */
    fun union(o: Box): Box {
        val l = min(left, o.left)
        val t = min(top, o.top)
        return Box(l, t, max(right, o.right) - l, max(bottom, o.bottom) - t)
    }

    /** The box [k] of the way to [to]. [k] may pass 1 a little, for a movement that swings past its end. */
    fun lerp(to: Box, k: Float): Box = Box(
        mix(left, to.left, k), mix(top, to.top, k),
        max(1, mix(width, to.width, k)), max(1, mix(height, to.height, k)),
    )

    private fun mix(a: Int, b: Int, k: Float): Int = (a + (b - a) * k).roundToInt()
}

/** The numbers behind the bar's movements, without any Android view, so they are unit tested. */
object BarMotion {
    /**
     * The panel's left edge at a snap position.
     * @param edge the gap to the screen's side at the two corner positions
     * @param tight when less than this much room is left beside the panel, it is centred anyway
     */
    fun left(snap: String, screenW: Int, width: Int, edge: Int, tight: Int): Int {
        val centred = (screenW - width) / 2
        if (screenW - width < tight) return centred
        return when (snap) {
            "top_left" -> edge
            "top_right" -> screenW - width - edge
            else -> centred
        }
    }

    /**
     * How wide the collapsed pill is: as wide as what it shows, but never narrower than [min]
     * or wider than [max]. While the agent works it only grows ([floor] is the widest it has
     * been since the work began), so the pill does not twitch with every new status word.
     */
    fun pillWidth(natural: Int, min: Int, max: Int, floor: Int): Int =
        max(max(natural, floor), min).coerceAtMost(max(max, 1))

    /** Longer for a long way, short for a small change; in milliseconds. */
    fun durationMs(from: Box, to: Box, density: Float): Long {
        val way = max(
            max(abs(from.left - to.left), abs(from.right - to.right)),
            max(abs(from.top - to.top), abs(from.bottom - to.bottom)),
        ) / density
        return (160 + way * 0.45f).toLong().coerceIn(160, 320)
    }
}
