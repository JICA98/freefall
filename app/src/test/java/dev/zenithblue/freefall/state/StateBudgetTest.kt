package dev.zenithblue.freefall.state

import dev.zenithblue.freefall.net.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StateBudgetTest {
    private fun node(id: Int, role: String, text: String, y: Int, flags: String = "", desc: String = "") =
        UiNode("e$id", role, text, desc, "", 0, y, 1000, y + 20, flags)

    private fun items(nodes: List<UiNode>) = nodes.mapIndexed { i, n -> StateBudget.Item(n, 1000L, i) }

    @Test
    fun aScreenUnderTheCapIsLeftAlone() {
        val nodes = listOf(node(1, "btn", "OK", 0, "c"), node(2, "txt", "Hello", 100))
        val fitted = StateBudget.fit("com.x", items(nodes))
        assertFalse(fitted.cut)
        assertEquals(nodes, fitted.nodes)
    }

    @Test
    fun countsExactlyWhatGoesOnTheWire() {
        val tricky = listOf(
            UiNode("e12", "btn", "Say \"hi\" \\ now\nplease", "tab\there", "id_1", 0, 5, 1000, 999, "cl", 2),
            UiNode("e3", "txt", "Größe: 5 €", "", "", 10, 20, 30, 40),
            UiNode("e4", "ime", "keyboard", "", "", 0, 600, 1000, 950, "", 0),
        )
        for (n in tricky) assertEquals(Protocol.node(n).toString().length, StateBudget.nodeChars(n))
        val json = "{\"pkg\":\"com.x\",\"n\":3,\"trunc\":false,\"nodes\":[" + tricky.joinToString(",") { Protocol.node(it).toString() } + "]}"
        assertEquals(json.length, StateBudget.screenChars("com.x", tricky))
        assertEquals((json.length + 3) / 4, StateBudget.screenTokens("com.x", tricky))
    }

    @Test
    fun textFarthestFromAnythingTappableGoesFirst() {
        val nodes = ArrayList<UiNode>()
        nodes.add(node(1, "btn", "Buy", 0, "c"))
        for (i in 0 until 40) nodes.add(node(i + 2, "txt", "Paragraph $i ".repeat(4).trim(), 50 + i * 20))
        val fitted = StateBudget.fit("com.x", items(nodes), maxTokens = 300)
        assertTrue(fitted.cut)
        assertTrue(StateBudget.screenTokens("com.x", fitted.nodes) <= 300)
        assertEquals("Buy", fitted.nodes.first().text)
        val kept = fitted.nodes.drop(1).map { it.id.drop(1).toInt() - 2 }
        assertEquals((0 until kept.size).toList(), kept) // the nearest paragraphs, in screen order
        assertTrue(fitted.nodes.all { it.text.length > 40 || it.text == "Buy" }) // nothing was shortened yet
    }

    @Test
    fun thenTextIsCutToFortyThenDescriptions() {
        val long = "A label that is well over forty characters long, fifty-nine"
        val buttons = (0 until 30).map { node(it + 1, "btn", long, it * 30, "c", desc = "A description that is also long enough to be cut down") }

        fun tokens(nodes: List<UiNode>) = StateBudget.screenTokens("com.x", nodes)
        val textCut = tokens(buttons.map { it.copy(text = it.text.take(40).trimEnd()) })
        val bothCut = tokens(buttons.map { it.copy(text = it.text.take(40).trimEnd(), desc = it.desc.take(40).trimEnd()) })
        val noDesc = tokens(buttons.map { it.copy(text = it.text.take(40).trimEnd(), desc = "") })
        assertTrue(tokens(buttons) > textCut && textCut > bothCut && bothCut > noDesc)

        // Cutting `t` alone is enough here: descriptions stay whole.
        val first = StateBudget.fit("com.x", items(buttons), maxTokens = textCut)
        assertTrue(first.cut)
        assertEquals(30, first.nodes.size)
        assertTrue(first.nodes.all { it.text.length <= 40 })
        assertTrue(first.nodes.all { it.desc.length > 40 })

        // One token tighter: descriptions are cut to forty too.
        val second = StateBudget.fit("com.x", items(buttons), maxTokens = textCut - 1)
        assertEquals(30, second.nodes.size)
        assertTrue(second.nodes.all { it.text.length <= 40 && it.desc.length <= 40 && it.desc.isNotEmpty() })

        // Tighter still: descriptions go, every button stays.
        val third = StateBudget.fit("com.x", items(buttons), maxTokens = bothCut - 1)
        assertEquals(30, third.nodes.size)
        assertTrue(third.nodes.all { it.desc.isEmpty() })
        assertTrue(tokens(third.nodes) <= bothCut - 1)
    }

    @Test
    fun theCapHoldsEvenWhenEverythingCanBeTapped() {
        val buttons = (0 until 120).map {
            StateBudget.Item(node(it + 1, "btn", "Button number $it with a long label", it * 8, "c"), area = (it + 1) * 100L, order = it)
        }
        val fitted = StateBudget.fit("com.x", buttons)
        assertTrue(fitted.cut)
        assertTrue(StateBudget.screenTokens("com.x", fitted.nodes) <= StateBudget.MAX_TOKENS)
        // The smallest targets went; the largest are all still there, in screen order.
        val ids = fitted.nodes.map { it.id.drop(1).toInt() }
        assertEquals(ids.sorted(), ids)
        assertEquals(120, ids.last())
        assertTrue(ids.size in 30..119)
        assertEquals((121 - ids.size..120).toList(), ids)
    }
}
