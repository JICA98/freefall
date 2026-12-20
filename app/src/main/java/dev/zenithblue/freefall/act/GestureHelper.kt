package dev.zenithblue.freefall.act

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** Touch gestures through AccessibilityService.dispatchGesture. Coordinates are screen pixels. */
object GestureHelper {
    const val TAP_MS = 50L
    const val LONG_PRESS_MS = 600L

    suspend fun tap(service: AccessibilityService, x: Float, y: Float, durationMs: Long = TAP_MS): Boolean {
        // A zero-length line: some versions treat a path with only a moveTo as empty.
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, y)
        }
        return dispatch(service, path, durationMs)
    }

    suspend fun swipe(
        service: AccessibilityService,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
    ): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return dispatch(service, path, durationMs)
    }

    /** True when the gesture completed, false when the system cancelled or refused it. */
    private suspend fun dispatch(service: AccessibilityService, path: Path, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            val gesture = try {
                GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L)))
                    .build()
            } catch (e: Exception) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
            val callback = object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }
            val accepted = try {
                service.dispatchGesture(gesture, callback, null)
            } catch (e: Exception) {
                false
            }
            if (!accepted && cont.isActive) cont.resume(false)
        }
}
