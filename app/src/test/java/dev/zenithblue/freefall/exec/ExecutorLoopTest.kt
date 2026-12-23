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

    /** [rules] off: the model decides every step, as before named steps were taken without it. */
    private fun start(engine: FakeEngine, rules: Boolean = false, afterActMs: Long = 0): ExecutorLoop {
        val l = ExecutorLoop(engine, { sent.add(Json.parseToJsonElement(it).jsonObject) }, { clock }, rules, pause = {}, afterActMs = afterActMs)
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

    // ---- Named steps without the model, and the loop's guards (DEVIATIONS items 92 and 93) ----

    private fun screen(seq: Long, pkg: String = "com.android.settings", vararg nodes: UiNode) =
        Protocol.state(ScreenState(seq, pkg, ".Settings", false, 0, true, false, false, 100L, 900_000_000L, nodes.toList()))

    private val display = UiNode("e30", "btn", "Display; Dark theme, font size", "", "", 0, 500, 1000, 580, "c")
    private val search = UiNode("e4", "edit", "Search settings", "", "search", 50, 100, 950, 160, "ce")
    private val darkOff = UiNode("e12", "sw", "Dark theme", "", "", 800, 300, 950, 360, "ck")

    /** Sends the screen, takes the act it gives, answers it and returns (act, exec_step). */
    private fun turn(l: ExecutorLoop, screen: String): Pair<JsonObject, JsonObject> {
        l.onMessage(screen)
        val act = next("act")
        l.onMessage(result(act["aid"]!!.jsonPrimitive.content))
        return act to next("exec_step")
    }

    @Test
    fun aNamedStepIsCarriedOutWithoutTheModel() {
        val engine = FakeEngine()
        val l = start(engine, rules = true)
        l.onMessage(subgoal("Turn on Dark theme"))
        next("get_state")
        val (tap, step) = turn(l, screen(7, nodes = arrayOf(display, search, darkOff)))
        assertEquals("""[{"tap":"e12"}]""", actions(tap).toString())
        assertEquals("rule", step["by"]!!.jsonPrimitive.content)
        assertEquals(0, step["prompt_tokens"]!!.jsonPrimitive.content.toInt())
        // In `out` the action reads as the model would have written it: the switch is e2 in reading order.
        assertEquals("""{"a":[{"tap":"e2"}]}""", step["out"]!!.jsonPrimitive.content)
        next("get_state")
        // The switch is on now: the step is finished, with the subgoal as its text, as the model does it.
        val (done, _) = turn(l, screen(8, nodes = arrayOf(display, search, darkOff.copy(flags = "ckK"))))
        assertEquals("""[{"done":"Turn on Dark theme"}]""", actions(done).toString())
        val end = next("exec_end")
        assertEquals("done", end["result"]!!.jsonPrimitive.content)
        assertEquals("Turn on Dark theme", end["text"]!!.jsonPrimitive.content)
        assertEquals(2, end["steps"]!!.jsonPrimitive.content.toInt())
        assertTrue("the model was asked", engine.prompts.isEmpty())
        assertEquals(0, l.stepsRun)
    }

    @Test
    fun aStepThatIsAlreadyTrueIsDoneAtOnce() {
        val engine = FakeEngine()
        val l = start(engine, rules = true)
        l.onMessage(subgoal("Turn on Dark theme"))
        next("get_state")
        val (done, _) = turn(l, screen(7, nodes = arrayOf(display, darkOff.copy(flags = "ckK"))))
        assertEquals("""[{"done":"Turn on Dark theme"}]""", actions(done).toString())
        assertEquals(1, next("exec_end")["steps"]!!.jsonPrimitive.content.toInt())
        assertTrue(engine.prompts.isEmpty())
    }

    private val pageList = UiNode("e1", "list", "", "", "list", 0, 200, 1000, 1000, "s")
    private val battery = UiNode("e31", "btn", "Battery; 100%", "", "", 0, 300, 1000, 380, "c")

    /** The rules scroll a page that has no such row to both ends; the answers say the list did not move. */
    private fun scanInVain(l: ExecutorLoop, seq: Long, vararg nodes: UiNode) {
        val (down, _) = turn(l, screen(seq, nodes = arrayOf(*nodes)))
        assertEquals("""[{"scroll":{"dir":"down"}}]""", actions(down).toString())
        next("get_state")
        val (up, _) = turn(l, screen(seq, nodes = arrayOf(*nodes)))
        assertEquals("""[{"scroll":{"dir":"up"}}]""", actions(up).toString())
        next("get_state")
    }

    @Test
    fun aThingOnAnotherPageIsFoundAfterTheModelWentThere() {
        // On the Battery page, "Open Display": not here. The model says where to go; the rules find the row there.
        val engine = FakeEngine("""{"a":[{"key":"back"}]}""")
        val l = start(engine, rules = true)
        l.onMessage(subgoal("Open Display"))
        next("get_state")
        scanInVain(l, 7, pageList, battery)
        val (back, step) = turn(l, screen(7, nodes = arrayOf(pageList, battery)))
        assertEquals("""[{"key":"back"}]""", actions(back).toString())
        assertEquals("model", step["by"]!!.jsonPrimitive.content)
        // The model saw what the rules had done.
        assertTrue(engine.prompts.poll(1, TimeUnit.SECONDS)!!.contains(""""last":[{"scroll":{"dir":"down"}},{"scroll":{"dir":"up"}}],"pkg""""))
        next("get_state")
        val (tap, tapped) = turn(l, screen(8, nodes = arrayOf(pageList, display, battery)))
        assertEquals("""[{"tap":"e30"}]""", actions(tap).toString())
        assertEquals("rule", tapped["by"]!!.jsonPrimitive.content)
        next("get_state")
        val (done, _) = turn(l, screen(9, nodes = arrayOf(darkOff)))
        assertEquals("""[{"done":"Open Display"}]""", actions(done).toString())
        assertEquals("done", next("exec_end")["result"]!!.jsonPrimitive.content)
        assertEquals("the model was asked once", 1, l.stepsRun)
    }

    @Test
    fun aThingThatIsOnNeitherPageEndsTheStepWithTheReason() {
        val engine = FakeEngine("""{"a":[{"key":"back"}]}""")
        val l = start(engine, rules = true)
        l.onMessage(subgoal("Open Developer options"))
        next("get_state")
        scanInVain(l, 7, pageList, battery)
        turn(l, screen(7, nodes = arrayOf(pageList, battery)))      // the model: back
        next("get_state")
        scanInVain(l, 8, pageList, display)
        val (gaveUp, step) = turn(l, screen(8, nodes = arrayOf(pageList, display)))
        val why = actions(gaveUp)[0].jsonObject["escalate"]!!.jsonPrimitive.content
        assertTrue(why, why.contains("“Developer options” is not on this screen") && why.contains("the page before"))
        assertEquals("rule", step["by"]!!.jsonPrimitive.content)
        val end = next("exec_end")
        assertEquals("escalate", end["result"]!!.jsonPrimitive.content)
        assertTrue(end["text"]!!.jsonPrimitive.content.contains("both ends"))
    }

    @Test
    fun theRulesAreNotAskedAgainOnAScreenTheyLeftToTheModel() {
        // Two rows called OK: the rules cannot tell, and say so only once for this screen.
        val ok1 = UiNode("e5", "btn", "OK", "", "", 0, 300, 400, 380, "c")
        val ok2 = UiNode("e6", "btn", "OK", "", "", 500, 300, 900, 380, "c")
        val engine = FakeEngine("""{"a":[{"wait":{"until":"stable"}}]}""", """{"a":[{"tap":"e1"}]}""")
        val l = start(engine, rules = true)
        l.onMessage(subgoal("Tap OK"))
        next("get_state")
        val (_, first) = turn(l, screen(7, nodes = arrayOf(ok1, ok2)))
        assertEquals("model", first["by"]!!.jsonPrimitive.content)
        next("get_state")
        val (act, second) = turn(l, screen(7, nodes = arrayOf(ok1, ok2)))
        assertEquals("model", second["by"]!!.jsonPrimitive.content)
        assertEquals("""[{"tap":"e5"}]""", actions(act).toString())
    }

    @Test
    fun whatTheRulesCannotReadGoesToTheModel() {
        val engine = FakeEngine("""{"a":[{"tap":"e2"}]}""")
        val l = start(engine, rules = true)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        val (act, step) = turn(l, state(7))
        assertEquals("""[{"tap":"e12"}]""", actions(act).toString())
        assertEquals("model", step["by"]!!.jsonPrimitive.content)
        assertEquals(700, step["prompt_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, engine.prompts.size)
    }

    @Test
    fun aSubgoalInModelModeIsNotTouchedByTheRules() {
        val engine = FakeEngine("""{"a":[{"tap":"e1"}]}""")
        val l = start(engine, rules = true)
        l.onMessage(Protocol.subgoal("s1", "Turn on Dark theme", "Make the phone dark", "model"))
        next("get_state")
        val (act, step) = turn(l, screen(7, nodes = arrayOf(display, search, darkOff)))
        // The model's own answer, right or wrong, is what goes out.
        assertEquals("""[{"tap":"e4"}]""", actions(act).toString())
        assertEquals("model", step["by"]!!.jsonPrimitive.content)
    }

    @Test
    fun whenTheRulesHandOverTheModelSeesWhatWasDone() {
        val engine = FakeEngine("""{"a":[{"wait":{"until":"stable"}}]}""")
        val l = start(engine, rules = true)
        l.onMessage(subgoal("Open Display"))
        next("get_state")
        val (tap, _) = turn(l, screen(7, nodes = arrayOf(display, search)))
        assertEquals("""[{"tap":"e30"}]""", actions(tap).toString())
        next("get_state")
        // The tap changed nothing. The rules do not try again; the model reads the screen.
        val (wait, step) = turn(l, screen(7, nodes = arrayOf(display, search)))
        assertEquals("wait", actions(wait)[0].jsonObject.keys.first())
        assertEquals("model", step["by"]!!.jsonPrimitive.content)
        // Display is e2 in reading order: the tap is in the model's `last` in its own ids.
        assertTrue(engine.prompts.poll(1, TimeUnit.SECONDS)!!.contains(""""last":[{"tap":"e2"}],"pkg""""))
    }

    @Test
    fun theSameStepOnAScreenItCameBackToIsGoingInCircles() {
        val tap = """{"a":[{"tap":"e1"}]}"""
        val engine = FakeEngine(tap, """{"a":[{"key":"enter"}]}""", tap)
        val l = start(engine)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        turn(l, screen(7, nodes = arrayOf(display, search)))
        next("get_state")
        turn(l, screen(8, nodes = arrayOf(search)))
        next("get_state")
        // The first screen again, under a new number, and the same answer to it.
        val (act, _) = turn(l, screen(9, nodes = arrayOf(display, search)))
        assertTrue(actions(act)[0].jsonObject["escalate"]!!.jsonPrimitive.content.contains("going in circles"))
        val end = next("exec_end")
        assertEquals("escalate", end["result"]!!.jsonPrimitive.content)
        assertEquals(3, end["steps"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun aDifferentStepOnAScreenItCameBackToIsNotACircle() {
        val engine = FakeEngine("""{"a":[{"tap":"e1"}]}""", """{"a":[{"key":"enter"}]}""", """{"a":[{"tap":"e2"}]}""")
        val l = start(engine)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        turn(l, screen(7, nodes = arrayOf(display, search)))
        next("get_state")
        turn(l, screen(8, nodes = arrayOf(search)))
        next("get_state")
        val (act, _) = turn(l, screen(9, nodes = arrayOf(display, search)))
        assertEquals("""[{"tap":"e30"}]""", actions(act).toString())
    }

    @Test
    fun goingBackOutOfTheAppEndsTheStep() {
        val engine = FakeEngine("""{"a":[{"key":"back"}]}""")
        val l = start(engine)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        turn(l, screen(7, nodes = arrayOf(display, search)))
        next("get_state")
        // The launcher is in front now. The model is not asked what to do there.
        val (act, step) = turn(l, screen(8, pkg = "com.android.launcher3", nodes = arrayOf(UiNode("e1", "btn", "Settings", "", "", 100, 100, 300, 300, "c"))))
        val why = actions(act)[0].jsonObject["escalate"]!!.jsonPrimitive.content
        assertTrue(why, why.contains("pressed back and left the app") && why.contains("com.android.settings"))
        assertEquals("rule", step["by"]!!.jsonPrimitive.content)
        assertEquals("escalate", next("exec_end")["result"]!!.jsonPrimitive.content)
        assertEquals(1, engine.prompts.size)
    }

    @Test
    fun goingBackInsideTheAppOrBackIntoItIsFine() {
        val engine = FakeEngine("""{"a":[{"tap":"e1"}]}""", """{"a":[{"key":"back"}]}""", """{"a":[{"done":"ok"}]}""")
        val l = start(engine)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        turn(l, screen(7, nodes = arrayOf(display, search)))
        next("get_state")
        // A share sheet of another package; back from there returns to the app the step began in.
        turn(l, screen(8, pkg = "com.android.intentresolver", nodes = arrayOf(search)))
        next("get_state")
        val (act, _) = turn(l, screen(9, nodes = arrayOf(display)))
        assertEquals("""[{"done":"ok"}]""", actions(act).toString())
    }

    @Test
    fun aStepThatTakesTooManyDecisionsIsEnded() {
        val engine = FakeEngine(*Array(ExecutorLoop.MAX_STEPS + 1) { """{"a":[{"scroll":{"dir":"down"}}]}""" })
        val l = start(engine)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        repeat(ExecutorLoop.MAX_STEPS) { i ->
            // A list that keeps moving: every screen is new.
            val (act, _) = turn(l, screen(10L + i, nodes = arrayOf(display.copy(text = "Row $i"))))
            assertEquals("scroll", actions(act)[0].jsonObject.keys.first())
            next("get_state")
        }
        val (act, _) = turn(l, screen(99, nodes = arrayOf(display.copy(text = "Row last"))))
        assertTrue(actions(act)[0].jsonObject["escalate"]!!.jsonPrimitive.content.contains("no result after ${ExecutorLoop.MAX_STEPS} steps"))
        assertEquals(12, ExecutorLoop.MAX_STEPS)
    }

    @Test
    fun aScreenWithNothingOnItIsLookedAtAgainNotDecidedOn() {
        val engine = FakeEngine("""{"a":[{"tap":"e1"}]}""")
        val l = start(engine)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        l.onMessage(screen(7, pkg = ""))
        next("get_state")
        assertTrue(engine.prompts.isEmpty())
        val (act, _) = turn(l, screen(8, nodes = arrayOf(display)))
        assertEquals("""[{"tap":"e30"}]""", actions(act).toString())
    }

    // ---- An action is answered before its screen is there ----

    @Test
    fun theScreenFromBeforeATapIsNotDecidedOnWhileTheNewOneIsOnItsWay() {
        val engine = FakeEngine("""{"a":[{"tap":"e1"}]}""", """{"a":[{"done":"ok"}]}""")
        val l = start(engine, afterActMs = 2000)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        val home = screen(7, nodes = arrayOf(display, search))
        l.onMessage(home)
        val tap = next("act")
        l.onMessage(result(tap["aid"]!!.jsonPrimitive.content))
        next("exec_step")
        next("get_state")
        // The app answers with what it has: still the old screen. The model is not asked about it.
        l.onMessage(home)
        nothingSent()
        assertEquals(1, engine.prompts.size)
        // The page the tap opened arrives: now it is.
        l.onMessage(screen(8, nodes = arrayOf(darkOff)))
        assertEquals("""[{"done":"ok"}]""", actions(next("act")).toString())
        assertTrue(engine.prompts.last().contains("Dark theme"))
    }

    @Test
    fun aTapThatChangesNothingIsSeenAsThatAfterTheWait() {
        val engine = FakeEngine("""{"a":[{"tap":"e1"}]}""", """{"a":[{"done":"ok"}]}""")
        val l = start(engine, afterActMs = 400)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        val home = screen(7, nodes = arrayOf(display, search))
        l.onMessage(home)
        val tap = next("act")
        val before = System.nanoTime()
        l.onMessage(result(tap["aid"]!!.jsonPrimitive.content))
        next("exec_step")
        next("get_state")
        l.onMessage(home)
        // Nothing else comes. When the wait is over the loop looks once more, and the unchanged
        // screen the app then answers with is what the tap led to.
        next("get_state")
        assertTrue(System.nanoTime() - before >= 350_000_000L)
        assertEquals(1, engine.prompts.size)
        l.onMessage(home)
        assertEquals("""[{"done":"ok"}]""", actions(next("act")).toString())
    }

    @Test
    fun aPageThatIsStillBeingReadWhenTheWaitIsOverIsWaitedFor() {
        // A slow phone: the page the tap opened takes longer to read than the wait.
        val engine = FakeEngine("""{"a":[{"tap":"e1"}]}""", """{"a":[{"done":"ok"}]}""")
        val l = start(engine, afterActMs = 200)
        l.onMessage(subgoal("Make the phone dark"))
        next("get_state")
        val home = ScreenState(7, "com.android.settings", ".Settings", false, 0, true, false, false, 100L, 900_000_000L, listOf(display, search))
        l.onMessage(Protocol.state(home))
        val tap = next("act")
        l.onMessage(result(tap["aid"]!!.jsonPrimitive.content))
        next("exec_step")
        next("get_state")
        l.onMessage(Protocol.state(home))
        next("get_state")
        // The app knows of changes it has not read yet: it answers with the old screen, marked as not stable.
        l.onMessage(Protocol.state(home.copy(stable = false)))
        nothingSent()
        assertEquals(1, engine.prompts.size)
        // The page, read: this is what the model is asked about.
        l.onMessage(screen(8, nodes = arrayOf(darkOff)))
        assertEquals("""[{"done":"ok"}]""", actions(next("act")).toString())
        assertTrue(engine.prompts.last().contains("Dark theme"))
    }

    @Test
    fun aStepDoesNotBeginOnAScreenTheAppCallsUnsettled() {
        // The planner opened an app a moment ago: the app still has the screen from before, and says so.
        val engine = FakeEngine()
        val l = start(engine, rules = true)
        l.onMessage(subgoal("Open Display"))
        next("get_state")
        val old = ScreenState(6, "com.android.settings", ".SubSettings", false, 0, false, false, false, 100L, 900_000_000L, listOf(darkOff))
        l.onMessage(Protocol.state(old))
        nothingSent()
        l.onMessage(screen(7, nodes = arrayOf(display, search)))
        assertEquals("""[{"tap":"e30"}]""", actions(next("act")).toString())
    }

    @Test
    fun aNamedTapWaitsForItsScreenInsteadOfHandingOver() {
        val engine = FakeEngine()
        val l = start(engine, rules = true, afterActMs = 2000)
        l.onMessage(subgoal("Open Display"))
        next("get_state")
        val home = screen(7, nodes = arrayOf(display, search))
        l.onMessage(home)
        val tap = next("act")
        assertEquals("""[{"tap":"e30"}]""", actions(tap).toString())
        l.onMessage(result(tap["aid"]!!.jsonPrimitive.content))
        next("exec_step")
        next("get_state")
        l.onMessage(home)
        nothingSent()
        l.onMessage(screen(8, nodes = arrayOf(darkOff)))
        assertEquals("""[{"done":"Open Display"}]""", actions(next("act")).toString())
        assertTrue(engine.prompts.isEmpty())
    }

    @Test
    fun aNamedStepThatBeginsOnTheHomeScreenWaitsForTheAppThatIsOpening() {
        val engine = FakeEngine()
        val l = start(engine, rules = true, afterActMs = 2000)
        l.onMessage(subgoal("Open Display"))
        next("get_state")
        // The planner has just opened Settings; the home screen is still what the app has.
        l.onMessage(screen(6, pkg = "com.android.launcher3", nodes = arrayOf(UiNode("e1", "btn", "Settings", "", "", 100, 100, 300, 300, "c"))))
        nothingSent()
        l.onMessage(screen(7, nodes = arrayOf(display, search)))
        assertEquals("""[{"tap":"e30"}]""", actions(next("act")).toString())
        assertTrue(engine.prompts.isEmpty())
    }

    // ---- An action the app did not carry out ----

    @Test
    fun aNamedTapOnAnElementThatWasGoneIsTriedAgainWithoutTheModel() {
        // The app was just starting: the screen the tap was decided on was an old one.
        val engine = FakeEngine()
        val l = start(engine, rules = true, afterActMs = 100)
        l.onMessage(subgoal("Open Display"))
        next("get_state")
        val home = screen(7, nodes = arrayOf(display, search))
        l.onMessage(home)
        val tap = next("act")
        val before = System.nanoTime()
        l.onMessage(result(tap["aid"]!!.jsonPrimitive.content, ok = false, err = "not_found"))
        next("exec_step")
        next("get_state")
        // The same rows again, now really there. It waits three times as long as after a tap that ran,
        // then looks once more.
        l.onMessage(home)
        next("get_state")
        assertTrue(System.nanoTime() - before >= 250_000_000L)
        l.onMessage(home)
        val again = next("act")
        assertEquals("""[{"tap":"e30"}]""", actions(again).toString())
        l.onMessage(result(again["aid"]!!.jsonPrimitive.content))
        assertEquals("rule", next("exec_step")["by"]!!.jsonPrimitive.content)
        next("get_state")
        l.onMessage(screen(8, nodes = arrayOf(darkOff)))
        assertEquals("""[{"done":"Open Display"}]""", actions(next("act")).toString())
        assertTrue(engine.prompts.isEmpty())
    }

    @Test
    fun aNamedTapThatIsRefusedTwiceGoesToTheModel() {
        val engine = FakeEngine("""{"a":[{"done":"ok"}]}""")
        val l = start(engine, rules = true)
        l.onMessage(subgoal("Open Display"))
        next("get_state")
        val home = screen(7, nodes = arrayOf(display, search))
        repeat(2) {
            l.onMessage(home)
            val tap = next("act")
            assertEquals("""[{"tap":"e30"}]""", actions(tap).toString())
            l.onMessage(result(tap["aid"]!!.jsonPrimitive.content, ok = false, err = "not_found"))
            assertEquals("rule", next("exec_step")["by"]!!.jsonPrimitive.content)
            next("get_state")
        }
        val (act, step) = turn(l, home)
        assertEquals("model", step["by"]!!.jsonPrimitive.content)
        assertEquals("""[{"done":"ok"}]""", actions(act).toString())
    }
}
