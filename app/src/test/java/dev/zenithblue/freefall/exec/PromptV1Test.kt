package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.Target
import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptV1Test {
    private fun state(vararg nodes: UiNode, pkg: String = "com.x", trunc: Boolean = false) =
        ScreenState(7, pkg, ".Main", false, 0, true, false, trunc, 0L, 1L, nodes.toList())

    /** A made-up model for which every character is one token: the budget's steps without a tokenizer. */
    private val perChar: (String) -> Int = { it.codePointCount(0, it.length) }

    /** Stable ids on purpose not in reading order, the way a real session hands them out. */
    private val screen = state(
        UiNode("e41", "btn", "Bottom", "", "", 0, 900, 1000, 950, "c"),
        UiNode("e3", "edit", "wifi", "Search", "query", 100, 50, 900, 100, "ceF"),
        UiNode("e17", "btn", "", "Back", "", 0, 50, 100, 100, "c"),
        UiNode("e2", "list", "", "", "results", 0, 100, 1000, 900, "s", 1),
        UiNode("e9", "txt", "Wi-Fi", "Wi-Fi", "", 150, 120, 800, 160),
    )

    @Test
    fun aSmallScreenIsOneHeaderLineAndOneLinePerElement() {
        val last = listOf(Json.parseToJsonElement("""{"open_app":"Settings"}"""))
        val turn = ModelPrompt.turn("Tap \"Wi-Fi\"", "Turn on Wi-Fi", last, screen, perChar)
        assertEquals(
            """{"subgoal":"Tap \"Wi-Fi\"","goal":"Turn on Wi-Fi","last":[{"open_app":"Settings"}],"pkg":"com.x","n":5,"trunc":false}""" + "\n" +
                "e1 btn d=\"Back\" c @5,8\n" +
                "e2 edit \"wifi\" d=\"Search\" #query ceF @50,8\n" +
                "e3 list #results s @50,50 w=1\n" +
                "e4 txt \"Wi-Fi\" @48,14\n" +
                "e5 btn \"Bottom\" c @50,92",
            turn.user,
        )
        assertEquals(5, turn.n)
        assertFalse(turn.trunc)
    }

    @Test
    fun theWholePromptIsTheChatTemplateAroundTheTurn() {
        val turn = ModelPrompt.turn("s", "g", emptyList(), screen, perChar)
        val prompt = ModelPrompt.build(turn.user)
        assertEquals(
            "<|im_start|>system\n${ModelPrompt.SYSTEM_V1}<|im_end|>\n<|im_start|>user\n${turn.user}<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n",
            prompt,
        )
        assertTrue(prompt.startsWith(ModelPrompt.FIXED_PREFIX))
        // What stays the same from step to step comes first, for the model's cache.
        assertTrue(turn.user.startsWith("""{"subgoal":"s","goal":"g","last":[]"""))
        assertEquals("""{"subgoal":"s","goal":"g","last":[""", turn.user.substring(0, turn.stable))
        assertEquals(48, ModelPrompt.MAX_TOKENS)
    }

    @Test
    fun theModelsIdsMapBackToStableIds() {
        val turn = ModelPrompt.turn("s", "g", emptyList(), screen, perChar)
        assertEquals(listOf(Action.Tap(Target.Id("e17"))), turn.view.parseOutput("""{"a":[{"tap":"e1"}]}"""))
        assertEquals(listOf(Action.Tap(Target.Id("e41"))), turn.view.parseOutput("""{"a":[{"tap":"e5"}]}<|im_end|>"""))
        assertTrue(turn.view.parseOutput("""{"a":[{"tap":"e6"}]}""").single() is Action.Escalate)
    }

    @Test
    fun whatWasDroppedCannotBeNamedAndTheRestIsNumberedAgain() {
        // 70 lines of text nobody can act on around two buttons: far more than the limit.
        val nodes = ArrayList<UiNode>()
        nodes.add(UiNode("e500", "btn", "Top", "", "", 0, 0, 100, 10, "c"))
        for (i in 1..70) nodes.add(UiNode("e${100 + i}", "txt", "Static text $i that takes up room, quite a lot of room in fact", "", "", 0, 10 + i * 12, 1000, 20 + i * 12))
        nodes.add(UiNode("e900", "btn", "End", "", "", 0, 990, 100, 1000, "c"))
        val turn = ModelPrompt.turn("s", "g", emptyList(), state(*nodes.toTypedArray()), perChar)
        assertTrue(turn.trunc)
        assertTrue(turn.n < nodes.size)
        val lines = turn.user.split("\n").drop(1)
        assertEquals(turn.n, lines.size)
        assertTrue(lines.sumOf { it.codePointCount(0, it.length) + 1 } <= PromptV1.MAX_TOKENS)
        assertEquals((1..turn.n).map { "e$it" }, lines.map { it.substringBefore(' ') })
        // Both buttons are still there, the last line is the bottom one, and its id maps to its stable id.
        assertEquals("e500", turn.view.stableId("e1"))
        assertEquals("e900", turn.view.stableId("e${turn.n}"))
        assertTrue(lines.last().contains("\"End\""))
        // An id beyond what is shown is not on this screen for the model.
        assertNull(turn.view.stableId("e${turn.n + 1}"))
        assertTrue(turn.view.parseOutput("""{"a":[{"tap":"e${turn.n + 1}"}]}""").single() is Action.Escalate)
    }

    @Test
    fun theBudgetIsWhatTheModelsTokenizerSays() {
        // 30 short buttons. A tokenizer that sees 10 tokens a line: 300, well under 900, nothing happens.
        val nodes = (1..30).map { UiNode("e$it", "btn", "Key $it", "", "", 0, it * 30, 1000, it * 30 + 20, "c") }
        val view = ModelView.ofModelNodes("com.x", false, nodes)
        val asked = ArrayList<String>()
        val cheap = PromptV1.render("s", "g", emptyList(), view, { asked.add(it); 10 })
        assertFalse(cheap.trunc)
        assertEquals(30, cheap.n)
        // Each line was handed over once, alone, with its newline, under the id the screen came with.
        assertEquals(30, asked.size)
        assertEquals("e1 btn \"Key 1\" c @50,4\n", asked[0])
        assertTrue(asked.all { it.endsWith("\n") && it.indexOf('\n') == it.length - 1 })

        // The same screen for a tokenizer that sees 31 tokens a line: 930, over. The elements all
        // can be acted on and have nothing to cut, so the bottom one goes: 29 * 31 = 899.
        val dear = PromptV1.render("s", "g", emptyList(), view, { 31 })
        assertTrue(dear.trunc)
        assertEquals(29, dear.n)
        assertNull(dear.view.stableId("e30"))

        // Exactly at the limit is not over it.
        assertFalse(PromptV1.render("s", "g", emptyList(), view, { 30 }).trunc)
        // And the limit can be given, for a model with another budget.
        assertEquals(10, PromptV1.render("s", "g", emptyList(), view, { 30 }, limit = 300).n)
    }

    @Test
    fun aLineIsCountedOnceHoweverOftenTheBudgetLooksAtIt() {
        val nodes = (1..120).map { UiNode("e$it", "btn", "A label that is longer than forty characters, number $it", "", "", 0, it * 8, 1000, it * 8 + 6, "c") }
        val calls = ArrayList<String>()
        val turn = PromptV1.render("s", "g", emptyList(), ModelView.ofModelNodes("com.x", false, nodes), { calls.add(it); 20 })
        assertTrue(turn.trunc)
        assertEquals(45, turn.n) // 45 * 20 = 900
        assertEquals(calls.size, calls.toSet().size)
        // Every element at 60 characters, then every element at 40: nothing else is ever asked.
        assertEquals(240, calls.size)
    }

    @Test
    fun centresRoundHalfToEven() {
        assertEquals(0, PromptV1.percent(10))   // 0.5 -> 0
        assertEquals(2, PromptV1.percent(30))   // 1.5 -> 2
        assertEquals(2, PromptV1.percent(50))   // 2.5 -> 2
        assertEquals(4, PromptV1.percent(70))   // 3.5 -> 4
        assertEquals(50, PromptV1.percent(1010)) // 50.5 -> 50
        assertEquals(100, PromptV1.percent(1990)) // 99.5 -> 100
        assertEquals(0, PromptV1.percent(-10))  // -0.5 -> 0
        assertEquals(-2, PromptV1.percent(-30)) // -1.5 -> -2
        assertEquals(1, PromptV1.percent(11))
        assertEquals(0, PromptV1.percent(9))
    }

    @Test
    fun stringsAreWrittenTheWayPythonWritesThem() {
        assertEquals("\"a\\\"b\\\\c\"", PromptV1.quote("a\"b\\c"))
        assertEquals("\"\\n\\r\\t\\b\\f\"", PromptV1.quote("\n\r\t\b\u000c"))
        assertEquals("\"\\u0001\\u001b\\u001f\"", PromptV1.quote("\u0001\u001b\u001f"))
        // Nothing else is escaped: not DEL, not the line separator, not anything outside ASCII, not a slash.
        assertEquals("\"\u007f\u2028é日😀/<>&\"", PromptV1.quote("\u007f\u2028é日😀/<>&"))
        // Limits count characters as Python does, so an emoji is one and is never cut in half.
        assertEquals("😀😀", PromptV1.first("😀😀😀", 2))
        assertEquals("ab", PromptV1.first("ab", 5))
    }

    @Test
    fun numbersInPreviousActionsAreWrittenTheWayPythonWritesThem() {
        for ((literal, python) in listOf(
            "500" to "500", "-7" to "-7", "-0" to "0", "true" to "true", "false" to "false",
            "1.5" to "1.5", "1.50" to "1.5", "100.0" to "100.0", "1e2" to "100.0", "0.0001" to "0.0001",
            "0.00001" to "1e-05", "1e16" to "1e+16", "1e15" to "1000000000000000.0", "-2.5e-7" to "-2.5e-07",
            "123456.789" to "123456.789", "0.0" to "0.0", "1.25e20" to "1.25e+20",
        )) assertEquals(literal, python, PromptV1.number(literal))
        val sb = StringBuilder()
        PromptV1.dump(Json.parseToJsonElement("""{"type":{"id":"e4","text":"é\n","submit":true},"n":[1, 2.0,null]}"""), sb)
        assertEquals("""{"type":{"id":"e4","text":"é\n","submit":true},"n":[1,2.0,null]}""", sb.toString())
    }
}
