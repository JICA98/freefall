package dev.zenithblue.freefall.state

/** Cutting text for the screen state. Plain Kotlin, unit tested. */
object Texts {
    /**
     * The first [max] UTF-16 units of [s], but never half a character: an emoji and other
     * characters outside the basic plane take two units (a surrogate pair), and a cut between
     * the two would leave a lone high surrogate, which is not text any more (it reaches the
     * model as "?"). So when the last kept unit is a high surrogate it is dropped too, and the
     * result is one unit shorter (docs/11 note 1). Nothing else changes: no trimming here.
     */
    fun cut(s: CharSequence, max: Int): String {
        if (max <= 0) return ""
        if (s.length <= max) return s.toString()
        val end = if (Character.isHighSurrogate(s[max - 1])) max - 1 else max
        return s.subSequence(0, end).toString()
    }
}
