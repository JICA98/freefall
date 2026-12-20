package dev.zenithblue.freefall.overlay

import android.content.Context
import android.content.res.Configuration
import android.os.Build

/**
 * The colours of the bar, the finger and the drawings (docs/08 §9). On Android 12+ the
 * surface and the accent come from the phone's own dynamic colours; older versions get fixed
 * ones. Light and dark follow the system.
 */
class Palette(context: Context, accentName: String, opacityPercent: Int) {
    val dark: Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    val accent: Int = when (val fixed = ACCENTS[accentName]) {
        null -> systemAccent(context) ?: DEFAULT_ACCENT
        else -> fixed
    }

    /** Text or icons on top of [accent]. */
    val onAccent: Int = if (luminance(accent) > 0.45) 0xFF101114.toInt() else 0xFFFFFFFF.toInt()

    private val surfaceOpaque: Int = systemSurface(context) ?: if (dark) 0xFF2A2B31.toInt() else 0xFFF6F7FB.toInt()

    /** The bar's background, with the opacity the user chose. */
    val surface: Int = withAlpha(surfaceOpaque, opacityPercent * 255 / 100)

    /** Fields and chips inside the bar. */
    val surfaceHigh: Int = if (dark) 0x33FFFFFF else 0x14000000
    val onSurface: Int = if (dark) 0xFFECEDF0.toInt() else 0xFF1A1B1F.toInt()
    val onSurfaceDim: Int = if (dark) 0xFFB4B6BD.toInt() else 0xFF55575E.toInt()
    val outline: Int = if (dark) 0x40FFFFFF else 0x30000000
    val amber: Int = 0xFFFFB300.toInt()
    val danger: Int = if (dark) 0xFFFF8A80.toInt() else 0xFFC62828.toInt()

    /** Under every drawing, so it shows on white and on black screens. */
    val drawingOutline: Int = 0xCC101114.toInt()

    companion object {
        const val DEFAULT_ACCENT = 0xFF2979FF.toInt()

        /** The accents the user can pick in Settings, besides "system". */
        val ACCENTS: Map<String, Int> = linkedMapOf(
            "blue" to 0xFF2979FF.toInt(),
            "teal" to 0xFF00897B.toInt(),
            "orange" to 0xFFEF6C00.toInt(),
            "pink" to 0xFFD81B60.toInt(),
            "violet" to 0xFF6750A4.toInt(),
        )

        fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

        fun luminance(color: Int): Double {
            val r = ((color shr 16) and 0xFF) / 255.0
            val g = ((color shr 8) and 0xFF) / 255.0
            val b = (color and 0xFF) / 255.0
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        private fun night(context: Context): Boolean =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        private fun systemAccent(context: Context): Int? {
            if (Build.VERSION.SDK_INT < 31) return null
            return try {
                context.getColor(if (night(context)) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
            } catch (e: Exception) {
                null
            }
        }

        private fun systemSurface(context: Context): Int? {
            if (Build.VERSION.SDK_INT < 31) return null
            return try {
                // Material's "surface container": a step lighter than a dark app's own background.
                context.getColor(if (night(context)) android.R.color.system_neutral1_800 else android.R.color.system_neutral1_50)
            } catch (e: Exception) {
                null
            }
        }
    }
}
