package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.net.Protocol
import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The executor's loop against a scripted model: what it sends to the app, and when. */
class ExecutorLoopTest {
    private class FakeEngine(vararg answers: String) : ExecEngine {
        val answers = ArrayDeque(answers.toList())
        val prompts = LinkedBlockingQueue<String>()
        val stables = LinkedBlockingQueue<List<String>>()
        @Volatile var cancels = 0
        @Volatile var hold: java.util.concurrent.CountDownLatch? = null
        @Volatile var next = ExecResult.OK

        override fun run(prompt: String, maxTokens: Int, stable: List<String>): ExecResult {
            prompts.add(prompt)
            stables.add(stable)
            hold?.await(5, TimeUnit.SECONDS)
            val code = next
            next = ExecResult.OK
            if (code != ExecResult.OK) return ExecResult(code, "it broke", promptTokens = 2000)
            return ExecResult(ExecResult.OK, answers.removeFirstOrNull() ?: """{"a":[{"done":"nothing left"}]}""", 700, 650, 9, 1500, 82_000, 410_000)
        }

        /** A made-up tokenizer: four characters a token. The loop only passes it on. */
        override fun tokens(text: String): Int = (text.length + 3) / 4

        override fun cancel() {
            cancels++
        }
    }

    private val sent = LinkedBlockingQueue<JsonObject>()
    private var clock = 1_000_000_000L
    private var loop: ExecutorLoop? = null

    private fun start(engine: FakeEngine): ExecutorLoop {
        val l = ExecutorLoop(engine, { sent.add(Json.parseToJsonElement(it).jsonObject) }, { clock })
        loop = l
        thread(isDaemon = true) { l.runSteps() }
        return l
    }

    @After
    fun stop() {
        loop?.close()
    }

    private fun next(type: String): JsonObject {
        val m = sent.poll(3, TimeUnit.SECONDS) ?: throw AssertionError("nothing was sent; expected $type")
        assertEquals(type, m["type"]!!.jsonPrimitive.content)
        return m
    }

    private fun nothingSent() = assertNull(sent.poll(300, TimeUnit.MILLISECONDS))

    /** Settings-like: the stable ids are not in reading order. */
    private fun state(seq: Long, stable: Boolean = true, ready: Long = 900_000_000L) = Protocol.state(
        ScreenState(
            seq, "com.android.settings", ".Settings", false, 0, stable, false, false, ready - 1000, ready,
            listOf(
                UiNode("e30", "btn", "Display", "", "", 0, 500, 1000, 580, "c"),
                UiNode("e4", "edit", "Search settings", "", "search", 50, 100, 950, 160, "ce"),
                UiNode("e12", "sw", "Dark theme", "", "", 800, 300, 950, 360, "ck"),
            ),
        ),
    )

    private fun subgoal(text: String = "Turn on dark theme", sg: String = "s1") = Protocol.subgoal(sg, text, "Make the phone dark")

    private fun result(aid: String, i: Int = 0, ok: Boolean = true, err: String? = null, start: Long = 1_400_000_000L) =
        """{"v":1,"type":"action_result","aid":"$aid","i":$i,"ok":$ok${if (err != null) ""","err":"$err"""" else ""},"t_recv_ns":${start - 1000},"t_exec_start_ns":$start,"t_exec_end_ns":${start + 5000},"state_seq":7}"""

    private fun actions(m: JsonObject): JsonArray = m["actions"]!!.jsonArray

    @Test
    fun aSubgoalAndASettledScreenGiveOneActOnStableIds() {
        val engine = FakeEngine("""{"a":[{"tap":"e2"}]}""")
        val l = start(engine)
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        val act = next("act")
        // e2 in reading order is the switch, whose stable id is e12.
        assertEquals("""[{"tap":"e12"}]""", actions(act).toString())
        assertEquals(7L, act["seq"]!!.jsonPrimitive.content.toLong())

        val prompt = engine.prompts.poll(1, TimeUnit.SECONDS)!!
        // Format v1 (docs/10): the fixed system part, one header line, one line per element.
        val header = """{"subgoal":"Turn on dark theme","goal":"Make the phone dark","last":[],"pkg":"com.android.settings","n":3,"trunc":false}"""
        assertTrue(prompt.startsWith("<|im_start|>system\n${ModelPrompt.SYSTEM_V1}<|im_end|>\n<|im_start|>user\n$header\ne1 edit "))
        assertTrue(prompt.endsWith("<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"))
        // The model sees its own numbering, top to bottom.
        assertTrue(prompt.contains("\ne2 sw "))
        assertFalse(prompt.contains("e12"))
        // The engine is told what the next prompts will share: the system part, and this subgoal's header.
        val stable = engine.stables.poll(1, TimeUnit.SECONDS)!!
        assertEquals(2, stable.size)
        assertEquals(ModelPrompt.FIXED_PREFIX, stable[0])
        assertEquals(ModelPrompt.FIXED_PREFIX + """{"subgoal":"Turn on dark theme","goal":"Make the phone dark","last":[""", stable[1])
        assertTrue(prompt.startsWith(stable[1]))
    }

    @Test
    fun theResultIsReportedAsAStepWithItsTimings() {
        val l = start(FakeEngine("""{"a":[{"tap":"e2"}]}"""))
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7, ready = 900_000_000L))
        val aid = next("act")["aid"]!!.jsonPrimitive.content
        l.onMessage(result(aid, start = 1_400_000_000L))
        val step = next("exec_step")
        assertEquals("s1", step["sg"]!!.jsonPrimitive.content)
        assertEquals(1, step["step"]!!.jsonPrimitive.content.toInt())
        assertEquals(700, step["prompt_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals(650, step["cached_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals(82.0, step["prefill_ms"]!!.jsonPrimitive.content.toDouble(), 0.001)
        assertEquals(410.0, step["generate_ms"]!!.jsonPrimitive.content.toDouble(), 0.001)
        // State ready at 0.9 s, dispatcher started at 1.4 s.
        assertEquals(500.0, step["total_ms"]!!.jsonPrimitive.content.toDouble(), 0.001)
        assertEquals("true", step["ok"]!!.jsonPrimitive.content)
        // Then it looks at the screen again for the next step.
        next("get_state")
    }

    @Test
    fun theNextPromptCarriesTheLastActionsAsTheModelWroteThem() {
        val engine = FakeEngine("""{"a":[{"tap":"e2"}]}""", """{"a":[{"done":"Dark theme is on"}]}""")
        val l = start(engine)
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        val aid = next("act")["aid"]!!.jsonPrimitive.content
        l.onMessage(result(aid))
        next("exec_step")
        next("get_state")
        l.onMessage(state(8))
        val done = next("act")
        assertEquals("""[{"done":"Dark theme is on"}]""", actions(done).toString())
        engine.prompts.poll(1, TimeUnit.SECONDS)
        assertTrue(engine.prompts.poll(1, TimeUnit.SECONDS)!!.contains(""""last":[{"tap":"e2"}],"pkg""""))
        // After done the subgoal is over: its result is reported, then its end, and nothing more is asked.
        l.onMessage(result(done["aid"]!!.jsonPrimitive.content))
        next("exec_step")
        val end = next("exec_end")
        assertEquals("s1", end["sg"]!!.jsonPrimitive.content)
        assertEquals("done", end["result"]!!.jsonPrimitive.content)
        assertEquals("Dark theme is on", end["text"]!!.jsonPrimitive.content)
        assertEquals(2, end["steps"]!!.jsonPrimitive.content.toInt())
        l.onMessage(state(9))
        nothingSent()
    }

    @Test
    fun nothingHappensWithoutASubgoalOrOnAnUnsettledScreen() {
        val engine = FakeEngine()
        val l = start(engine)
        l.onMessage(state(7))
        nothingSent()
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(8, stable = false))
        nothingSent()
        assertTrue(engine.prompts.isEmpty())
        // A diff that says the screen has settled makes it ask for the whole screen.
        l.onMessage("""{"v":1,"type":"diff","seq":9,"base":8,"stable":true,"loading":false}""")
        next("get_state")
        l.onMessage(state(9))
        next("act")
    }

    @Test
    fun whatTheModelWritesWrongBecomesOneEscalate() {
        val l = start(FakeEngine("tap the switch", """{"a":[{"tap":"e9"}]}"""))
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        val first = next("act")
        assertTrue(actions(first)[0].jsonObject["escalate"]!!.jsonPrimitive.content.startsWith("model output:"))
        // escalate ends the subgoal
        l.onMessage(result(first["aid"]!!.jsonPrimitive.content))
        next("exec_step")
        val end = next("exec_end")
        assertEquals("escalate", end["result"]!!.jsonPrimitive.content)
        assertTrue(end["text"]!!.jsonPrimitive.content.startsWith("model output:"))
        nothingSent()

        l.onMessage(subgoal(sg = "s2"))
        next("get_state")
        l.onMessage(state(8))
        val second = next("act")
        assertTrue(actions(second)[0].jsonObject["escalate"]!!.jsonPrimitive.content.contains("e9"))
    }

    @Test
    fun aTouchCancelsTheModelAndNothingIsSentUntilResumed() {
        val engine = FakeEngine("""{"a":[{"tap":"e2"}]}""", """{"a":[{"tap":"e3"}]}""")
        val gate = java.util.concurrent.CountDownLatch(1)
        engine.hold = gate
        val l = start(engine)
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        assertNotNull(engine.prompts.poll(2, TimeUnit.SECONDS))   // the model is thinking
        l.onMessage("""{"v":1,"type":"paused","by":"user","t_ns":1}""")
        assertTrue(engine.cancels >= 1)
        gate.countDown()                                           // its answer arrives after the pause
        nothingSent()
        engine.hold = null
        l.onMessage("""{"v":1,"type":"resumed","t_ns":2}""")
        next("get_state")
        l.onMessage(state(8))
        assertEquals("""[{"tap":"e30"}]""", actions(next("act")).toString())
    }

    @Test
    fun stoppedDropsTheSubgoal() {
        val l = start(FakeEngine())
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage("""{"v":1,"type":"stopped","by":"user"}""")
        assertEquals("stopped", next("exec_end")["result"]!!.jsonPrimitive.content)
        l.onMessage("""{"v":1,"type":"resumed","t_ns":2}""")
        l.onMessage(state(7))
        nothingSent()
    }

    @Test
    fun aNewSubgoalReplacesTheOldOneAndOldResultsAreIgnored() {
        val engine = FakeEngine("""{"a":[{"tap":"e2"}]}""", """{"a":[{"tap":"e1"}]}""")
        val l = start(engine)
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        val old = next("act")["aid"]!!.jsonPrimitive.content
        l.onMessage(subgoal("Search for wifi", "s2"))
        val replaced = next("exec_end")
        assertEquals("s1", replaced["sg"]!!.jsonPrimitive.content)
        assertEquals("replaced", replaced["result"]!!.jsonPrimitive.content)
        next("get_state")
        l.onMessage(result(old))          // belongs to the subgoal that was replaced
        l.onMessage(state(8))
        val act = next("act")
        assertEquals("""[{"tap":"e4"}]""", actions(act).toString())
        engine.prompts.poll(1, TimeUnit.SECONDS)
        assertTrue(engine.prompts.poll(1, TimeUnit.SECONDS)!!.contains(""""subgoal":"Search for wifi","goal":"Make the phone dark","last":[]"""))
    }

    @Test
    fun theSameAnswerOnTheSameScreenThreeTimesIsGivenUp() {
        val same = """{"a":[{"tap":"e2"}]}"""
        val l = start(FakeEngine(same, same, same))
        l.onMessage(subgoal())
        next("get_state")
        repeat(2) {
            l.onMessage(state(7))
            val aid = next("act")["aid"]!!.jsonPrimitive.content
            l.onMessage(result(aid, ok = false, err = "not_actionable"))
            assertEquals("false", next("exec_step")["ok"]!!.jsonPrimitive.content)
            next("get_state")
        }
        l.onMessage(state(7))
        val last = next("act")
        assertTrue(actions(last)[0].jsonObject["escalate"]!!.jsonPrimitive.content.contains("no change"))
    }

    @Test
    fun aRefusalByTheUserOrTheGateEndsTheSubgoal() {
        val l = start(FakeEngine("""{"a":[{"tap":"e2"}]}"""))
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        val aid = next("act")["aid"]!!.jsonPrimitive.content
        l.onMessage(result(aid, ok = false, err = "cancelled_by_user"))
        next("exec_step")
        val end = next("exec_end")
        assertEquals("failed", end["result"]!!.jsonPrimitive.content)
        assertEquals("cancelled_by_user", end["text"]!!.jsonPrimitive.content)
        l.onMessage(state(8))
        nothingSent()
    }

    @Test
    fun theLoopsOwnGivingUpEndsTheSubgoalAsAnEscalate() {
        val engine = FakeEngine()
        engine.next = ExecResult.TOO_LONG
        val l = start(engine)
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        val act = next("act")
        l.onMessage(result(act["aid"]!!.jsonPrimitive.content))
        next("exec_step")
        val end = next("exec_end")
        assertEquals("escalate", end["result"]!!.jsonPrimitive.content)
        assertTrue(end["text"]!!.jsonPrimitive.content.contains("does not fit"))
        assertEquals(1, end["steps"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun aSubgoalTakenBackStopsTheModelAndIsReportedOnce() {
        val engine = FakeEngine("""{"a":[{"tap":"e2"}]}""")
        val l = start(engine)
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        val aid = next("act")["aid"]!!.jsonPrimitive.content
        // Another subgoal's name takes nothing back.
        l.onMessage("""{"v":1,"type":"subgoal_cancel","sg":"s9"}""")
        nothingSent()
        l.onMessage("""{"v":1,"type":"subgoal_cancel","sg":"s1"}""")
        val end = next("exec_end")
        assertEquals("cancelled", end["result"]!!.jsonPrimitive.content)
        assertEquals("s1", end["sg"]!!.jsonPrimitive.content)
        assertTrue(engine.cancels >= 1)
        // The answer to its last action and the next screen are for nobody now.
        l.onMessage(result(aid))
        l.onMessage(state(8))
        l.onMessage("""{"v":1,"type":"subgoal_cancel"}""")
        nothingSent()
    }

    @Test
    fun aScreenThatDoesNotFitTheModelIsEscalated() {
        val engine = FakeEngine()
        engine.next = ExecResult.TOO_LONG
        val l = start(engine)
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        assertTrue(actions(next("act"))[0].jsonObject["escalate"]!!.jsonPrimitive.content.contains("does not fit"))
    }

    @Test
    fun aBatchWaitsForItsLastResult() {
        val l = start(FakeEngine("""{"a":[{"tap":"e1"},{"type":{"id":"e1","text":"wifi"}}]}"""))
        l.onMessage(subgoal())
        next("get_state")
        l.onMessage(state(7))
        val act = next("act")
        assertEquals("""[{"tap":"e4"},{"type":{"id":"e4","text":"wifi"}}]""", actions(act).toString())
        val aid = act["aid"]!!.jsonPrimitive.content
        l.onMessage(result(aid, i = 0))
        next("exec_step")
        nothingSent()                       // the second action is still running
        l.onMessage(result(aid, i = 1))
        next("get_state")
    }
}
