package dev.zenithblue.freefall.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** docs/11 note 1: a cut never leaves half an emoji. */
class TextsTest {
    private val smile = "\uD83D\uDE00" // one emoji, two UTF-16 units

    @Test
    fun aTextThatFitsIsLeftAlone() {
        assertEquals("", Texts.cut("", 60))
        assertEquals("abc", Texts.cut("abc", 3))
        assertEquals("ab$smile", Texts.cut("ab$smile", 4))
        assertEquals("", Texts.cut("abc", 0))
    }

    @Test
    fun aCutBetweenCharactersIsAPlainCut() {
        assertEquals("abc", Texts.cut("abcdef", 3))
        assertEquals("a$smile", Texts.cut("a${smile}bc", 3))   // the pair ends exactly at the cut
        assertEquals("日本語", Texts.cut("日本語の説明", 3))        // one unit each: nothing special
    }

    @Test
    fun aCutInsideAPairDropsTheWholePair() {
        val cut = Texts.cut("ab${smile}cd", 3)
        assertEquals("ab", cut)
        assertFalse(cut.any { it.isSurrogate() })
        // 59 letters and an emoji at units 60 and 61: the 60-unit cut keeps 59.
        val label = "a".repeat(59) + smile + " and more"
        assertEquals("a".repeat(59), Texts.cut(label, 60))
        // One letter fewer and the emoji fits whole.
        assertEquals("a".repeat(58) + smile, Texts.cut("a".repeat(58) + smile + " and more", 60))
    }

    @Test
    fun onlyTheHalfPairGoesNothingIsTrimmed() {
        assertEquals("ab ", Texts.cut("ab ${smile}cd", 4))
        // Several emoji in a row: the cut falls back by one unit at most.
        val row = smile.repeat(10)
        assertEquals(smile.repeat(2), Texts.cut(row, 5))
        assertEquals(smile.repeat(2), Texts.cut(row, 4))
    }

    @Test
    fun theStateBuilderAndTheBudgetUseIt() {
        val label = "a".repeat(59) + smile + " and more"
        val cleaned = ScreenStateBuilder.clean(label)
        assertEquals(59, cleaned.length)
        assertFalse(cleaned.any { it.isSurrogate() })
        assertEquals(60, ScreenStateBuilder.clean("a".repeat(58) + smile + " and more").length)

        // The budget's cut to 40: same rule, then its own trimEnd.
        val text = "b".repeat(38) + " " + smile + "tail that makes this label long enough"
        val nodes = (0 until 40).map {
            UiNode(id = "e${it + 1}", role = "btn", text = text, desc = "", rid = "", x1 = 0, y1 = it * 20, x2 = 1000, y2 = it * 20 + 18, flags = "c", window = -1)
        }
        val fitted = StateBudget.fit("com.x", nodes.mapIndexed { i, n -> StateBudget.Item(n, 1000L, i) }, maxTokens = 500)
        assertTrue(fitted.cut)
        assertTrue(fitted.nodes.isNotEmpty())
        for (n in fitted.nodes) {
            assertEquals("b".repeat(38), n.text) // 39 units kept, then the space is trimmed
        }
    }
}
