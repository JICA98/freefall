package dev.zenithblue.freefall.overlay

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.Dir
import dev.zenithblue.freefall.act.KeyName
import dev.zenithblue.freefall.act.Target
import dev.zenithblue.freefall.state.RawNode

/** Action speed (docs/08 §3): how long the finger takes to travel to its target. */
enum class Speed(val wire: String, val moveMs: Long) {
    FAST("fast", 0), BALANCED("balanced", 120), DELIBERATE("deliberate", 350);

    /** How long the dispatcher holds an action back so the finger gets there first. Only Deliberate waits. */
    val waitMs: Long get() = if (this == DELIBERATE) moveMs else 0L

    companion object {
        fun of(wire: String?): Speed = values().firstOrNull { it.wire == wire } ?: BALANCED
    }
}

/** What the finger shows for one action, in screen pixels. Pure data, unit tested. */
sealed class FingerEffect {
    data class Tap(val x: Float, val y: Float) : FingerEffect()
    data class LongPress(val x: Float, val y: Float, val ms: Long) : FingerEffect()
    data class Swipe(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val ms: Long) : FingerEffect()

    /** The field that is typed into; [password] fields get the outline but never any text. */
    data class Type(val left: Float, val top: Float, val right: Float, val bottom: Float, val password: Boolean) : FingerEffect()
    data class Key(val key: KeyName) : FingerEffect()
    data class OpenApp(val pkg: String, val label: String) : FingerEffect()
    object None : FingerEffect()
}

object FingerPlan {
    const val LONG_PRESS_MS = 600L
    const val SCROLL_MS = 300L

    /**
     * @param target the element the dispatcher resolved for the action, when it has one
     * @param w,h the screen in pixels
     */
    fun effect(action: Action, target: RawNode?, w: Int, h: Int): FingerEffect = when (action) {
        is Action.Tap -> point(action.target, target, w, h)?.let { FingerEffect.Tap(it[0], it[1]) } ?: FingerEffect.None
        is Action.LongPress -> point(action.target, target, w, h)?.let { FingerEffect.LongPress(it[0], it[1], LONG_PRESS_MS) } ?: FingerEffect.None
        is Action.Type ->
            if (target != null && target.area > 0) {
                FingerEffect.Type(target.left.toFloat(), target.top.toFloat(), target.right.toFloat(), target.bottom.toFloat(), target.password)
            } else {
                FingerEffect.None
            }
        is Action.Scroll -> {
            // The finger moves against the content: scrolling down drags upwards.
            val l = target?.left?.toFloat() ?: 0f
            val t = target?.top?.toFloat() ?: 0f
            val r = target?.right?.toFloat() ?: w.toFloat()
            val b = target?.bottom?.toFloat() ?: h.toFloat()
            val cx = (l + r) / 2f
            val cy = (t + b) / 2f
            val dx = (r - l) * 0.3f
            val dy = (b - t) * 0.3f
            when (action.dir) {
                Dir.DOWN -> FingerEffect.Swipe(cx, cy + dy, cx, cy - dy, SCROLL_MS)
                Dir.UP -> FingerEffect.Swipe(cx, cy - dy, cx, cy + dy, SCROLL_MS)
                Dir.RIGHT -> FingerEffect.Swipe(cx + dx, cy, cx - dx, cy, SCROLL_MS)
                Dir.LEFT -> FingerEffect.Swipe(cx - dx, cy, cx + dx, cy, SCROLL_MS)
            }
        }
        is Action.Swipe -> FingerEffect.Swipe(
            action.x1 * w / 1000f, action.y1 * h / 1000f, action.x2 * w / 1000f, action.y2 * h / 1000f, action.ms.toLong(),
        )
        is Action.Key -> FingerEffect.Key(action.key)
        is Action.OpenApp -> FingerEffect.OpenApp(action.pkg, action.label ?: action.pkg.substringAfterLast('.'))
        is Action.OpenUrl, is Action.WaitMs, Action.WaitStable, is Action.Done, is Action.Escalate -> FingerEffect.None
    }

    private fun point(t: Target, target: RawNode?, w: Int, h: Int): FloatArray? = when (t) {
        is Target.Point -> floatArrayOf(t.x * w / 1000f, t.y * h / 1000f)
        is Target.Id -> target?.takeIf { it.area > 0 }?.let { floatArrayOf((it.left + it.right) / 2f, (it.top + it.bottom) / 2f) }
    }
}
