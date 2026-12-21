package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Kotlin port of the v1 prompt format against `tools/executor_v1/to_v1.py`, byte for byte.
 *
 * `tools/tests/golden_v1` holds, for each case, a ModelView dump (`.in.json`) and what to_v1.py
 * makes of it (`.user.txt`, `.ids.json`); `tools/executor_v1/make_golden.py` writes those and
 * `tools/tests/test_golden_v1.py` checks that they are still what to_v1.py gives.
 *
 * The budget counts tokens. The counts come from `token_counts.tsv` ([GoldenTokens]), which
 * to_v1.py's run wrote with the model's tokenizer.
 */
class PromptV1GoldenTest {
    private val dir = GoldenTokens.dir

    private fun cases(): List<String> =
        dir.listFiles()!!.map { it.name }.filter { it.endsWith(".in.json") }.map { it.removeSuffix(".in.json") }.sorted()

    private fun bytes(name: String): ByteArray = File(dir, name).readBytes()

    private class Input(val subgoal: String, val goal: String, val last: List<JsonElement>, val view: ModelView)

    /** A dump as to_v1.py reads it, turned back into the view it was written from. */
    private fun input(case: String): Input {
        val u = Json.parseToJsonElement(String(bytes("$case.in.json"), Charsets.UTF_8)).jsonObject
        val screen = u["screen"]!!.jsonObject
        val nodes = screen["nodes"]!!.jsonArray.map { e ->
            val n = e as JsonObject
            val b = n["b"]!!.jsonArray.map { it.jsonPrimitive.int }
            UiNode(
                id = n["id"]!!.jsonPrimitive.content,
                role = n["r"]!!.jsonPrimitive.content,
                text = n["t"]?.jsonPrimitive?.content ?: "",
                desc = n["d"]?.jsonPrimitive?.content ?: "",
                rid = n["rid"]?.jsonPrimitive?.content ?: "",
                x1 = b[0], y1 = b[1], x2 = b[2], y2 = b[3],
                flags = n["f"]?.jsonPrimitive?.content ?: "",
                window = n["w"]?.jsonPrimitive?.int ?: -1,
            )
        }
        val view = ModelView.ofModelNodes(screen["pkg"]!!.jsonPrimitive.content, screen["trunc"]!!.jsonPrimitive.boolean, nodes)
        return Input(u["subgoal"]!!.jsonPrimitive.content, u["goal"]!!.jsonPrimitive.content, u["last"]!!.jsonArray.toList(), view)
    }

    @Test
    fun thereAreAtLeastTwentyCases() {
        assertTrue("only ${cases().size} cases in $dir", cases().size >= 20)
    }

    @Test
    fun theUserTurnIsWhatToV1WritesByteForByte() {
        for (case in cases()) {
            val i = input(case)
            val turn = PromptV1.render(i.subgoal, i.goal, i.last, i.view, GoldenTokens.counter())
            val want = bytes("$case.user.txt")
            val got = turn.user.toByteArray(Charsets.UTF_8)
            // The texts first, so that a failure shows where they part.
            assertEquals(case, String(want, Charsets.UTF_8), turn.user)
            assertArrayEquals(case, want, got)
        }
    }

    @Test
    fun theIdsAreRenumberedTheWayToV1DoesIt() {
        for (case in cases()) {
            val i = input(case)
            val turn = PromptV1.render(i.subgoal, i.goal, i.last, i.view, GoldenTokens.counter())
            val want = Json.parseToJsonElement(String(bytes("$case.ids.json"), Charsets.UTF_8)).jsonObject
            // to_v1.py: the id in the dump -> the id on the line. Here the dump's ids stand in for stable ids.
            val got = (1..turn.n).associate { turn.view.stableId("e$it")!! to "e$it" }
            assertEquals(case, want.mapValues { it.value.jsonPrimitive.content }, got)
            assertEquals(case, want.size, turn.n)
            // The header says the same number, and the lines carry e1…eN in order.
            val lines = turn.user.split("\n")
            assertEquals(case, turn.n, Json.parseToJsonElement(lines[0]).jsonObject["n"]!!.jsonPrimitive.int)
            assertEquals(case, turn.trunc, Json.parseToJsonElement(lines[0]).jsonObject["trunc"]!!.jsonPrimitive.boolean)
            assertEquals(case, (1..turn.n).map { "e$it" }, lines.drop(1).map { it.substringBefore(' ') })
        }
    }

    /**
     * The port asks the tokenizer about exactly the lines to_v1.py asked about, no more and no
     * fewer: the same elements were weighed at the same text lengths in every step.
     */
    @Test
    fun theLinesThatAreCountedAreTheOnesToV1Counted() {
        val asked = HashSet<String>()
        for (case in cases()) {
            val i = input(case)
            val calls = ArrayList<String>()
            PromptV1.render(i.subgoal, i.goal, i.last, i.view, { text -> calls.add(text); GoldenTokens.counter(asked)(text) })
            assertEquals("$case: a line was counted twice", calls.size, calls.toSet().size)
        }
        assertEquals(GoldenTokens.table.keys.sorted(), asked.sorted())
    }

    @Test
    fun theBudgetCasesEndWhereTheyAreMeantTo() {
        fun head(case: String) = Json.parseToJsonElement(String(bytes("$case.user.txt"), Charsets.UTF_8).substringBefore('\n')).jsonObject
        fun kept(case: String) = head(case)["n"]!!.jsonPrimitive.int
        fun given(case: String) = input(case).view.n
        // Exactly 900 tokens: untouched. One more: marked, and the last element is gone.
        assertEquals(given("53-exactly-at-the-limit"), kept("53-exactly-at-the-limit"))
        assertEquals(false, head("53-exactly-at-the-limit")["trunc"]!!.jsonPrimitive.boolean)
        assertEquals(given("54-one-over-the-limit") - 1, kept("54-one-over-the-limit"))
        assertEquals(true, head("54-one-over-the-limit")["trunc"]!!.jsonPrimitive.boolean)
        // Cutting the text is enough (descriptions stay); then descriptions have to go; then elements.
        assertEquals(given("46-budget-cut-text"), kept("46-budget-cut-text"))
        assertTrue(String(bytes("46-budget-cut-text.user.txt"), Charsets.UTF_8).contains(" d="))
        assertEquals(given("47-budget-drop-desc"), kept("47-budget-drop-desc"))
        assertTrue(!String(bytes("47-budget-drop-desc.user.txt"), Charsets.UTF_8).contains(" d="))
        assertTrue(kept("48-budget-drop-from-bottom") < given("48-budget-drop-from-bottom"))
        assertTrue(kept("56-budget-other-scripts") < given("56-budget-other-scripts"))
    }

    @Test
    fun theSystemTextAndTheWholePromptAreTheTrainedOnes() {
        assertEquals(String(bytes("system_v1.txt"), Charsets.UTF_8), ModelPrompt.SYSTEM_V1)
        val i = input("01-docs10-example")
        val turn = PromptV1.render(i.subgoal, i.goal, i.last, i.view, GoldenTokens.counter())
        assertArrayEquals(bytes("example.prompt.txt"), ModelPrompt.build(turn.user).toByteArray(Charsets.UTF_8))
    }
}
