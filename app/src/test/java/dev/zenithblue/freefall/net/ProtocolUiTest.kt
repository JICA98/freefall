package dev.zenithblue.freefall.net

import dev.zenithblue.freefall.overlay.DrawItem
import dev.zenithblue.freefall.overlay.DrawKind
import dev.zenithblue.freefall.overlay.Pt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The messages docs/08 §6 adds to protocol v1. */
class ProtocolUiTest {
    @Test
    fun drawParsesTheFiveKindsOfTheSpec() {
        val msg = Protocol.parseInbound(
            """{"v":1,"type":"draw","items":[
              {"did":"d1","kind":"circle","target":"e9","label":"Tap here","ms":0},
              {"did":"d2","kind":"arrow","from":{"x":500,"y":300},"target":"e14"},
              {"did":"d3","kind":"note","at":{"x":120,"y":700},"text":"Dark theme lives under Display"},
              {"did":"d4","kind":"pointer","target":"e22"},
              {"did":"d5","kind":"path","pts":[[100,100],[140,120],[180,160]],"closed":false}
            ]}"""
        )
        assertEquals(
            Inbound.Draw(
                listOf(
                    DrawItem("d1", DrawKind.CIRCLE, target = "e9", text = "Tap here"),
                    DrawItem("d2", DrawKind.ARROW, target = "e14", from = Pt(500, 300)),
                    DrawItem("d3", DrawKind.NOTE, at = Pt(120, 700), text = "Dark theme lives under Display"),
                    DrawItem("d4", DrawKind.POINTER, target = "e22"),
                    DrawItem("d5", DrawKind.PATH, pts = listOf(Pt(100, 100), Pt(140, 120), Pt(180, 160))),
                )
            ),
            msg,
        )
        val timed = Protocol.parseInbound("""{"v":1,"type":"draw","items":[{"did":"a.b-c_1","kind":"circle","at":{"x":0,"y":1000},"ms":3000}]}""")
        assertEquals(3000, (timed as Inbound.Draw).items[0].ms)
    }

    @Test
    fun aBadDrawingRefusesTheWholeMessage() {
        fun invalid(items: String) {
            val m = Protocol.parseInbound("""{"v":1,"type":"draw","items":$items}""")
            assertTrue("$items -> $m", m is Inbound.Invalid)
        }
        invalid("[]")
        invalid("""[{"kind":"circle","target":"e9"}]""") // no did
        invalid("""[{"did":"d 1","kind":"circle","target":"e9"}]""") // a space in the did
        invalid("""[{"did":"d1","kind":"star","target":"e9"}]""")
        invalid("""[{"did":"d1","kind":"circle"}]""") // nothing to circle
        invalid("""[{"did":"d1","kind":"circle","target":"Display"}]""") // not an element id
        invalid("""[{"did":"d1","kind":"note","at":{"x":1,"y":1}}]""") // a note without words
        invalid("""[{"did":"d1","kind":"note","at":{"x":1001,"y":1},"text":"x"}]""")
        invalid("""[{"did":"d1","kind":"path","pts":[[1,1]]}]""")
        invalid("""[{"did":"d1","kind":"path","pts":[[1,1],[2000,2]]}]""")
        invalid("""[{"did":"d1","kind":"circle","target":"e9"},{"did":"d2","kind":"star"}]""")
        invalid("[" + (1..21).joinToString(",") { """{"did":"d$it","kind":"pointer","target":"e1"}""" } + "]")
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"draw"}""") is Inbound.Invalid)
    }

    @Test
    fun clearSayStatusAndNotice() {
        assertEquals(Inbound.Clear(listOf("d1", "d2")), Protocol.parseInbound("""{"v":1,"type":"clear","dids":["d1","d2"]}"""))
        assertEquals(Inbound.Clear(null), Protocol.parseInbound("""{"v":1,"type":"clear"}"""))
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"clear","dids":"d1"}""") is Inbound.Invalid)

        assertEquals(Inbound.Say("Opening Display…", false), Protocol.parseInbound("""{"v":1,"type":"say","text":"Opening Display…","stream":false}"""))
        assertEquals(Inbound.Say(" and then", true), Protocol.parseInbound("""{"v":1,"type":"say","text":" and then","stream":true}"""))
        assertEquals(Inbound.Say("old style"), Protocol.parseInbound("""{"v":1,"type":"say","text":"old style"}"""))
        assertEquals(Protocol.MAX_SAY, (Protocol.parseInbound("""{"v":1,"type":"say","text":"${"x".repeat(2000)}"}""") as Inbound.Say).text.length)

        assertEquals(Inbound.Status("Step 2 of 4 · Display settings"), Protocol.parseInbound("""{"v":1,"type":"status","text":"Step 2 of 4 · Display settings"}"""))
        assertEquals(Inbound.Notice("20% of this week's usage", 20000), Protocol.parseInbound("""{"v":1,"type":"notice","text":"20% of this week's usage","ms":20000}"""))
        assertEquals(Inbound.Notice("hello", Protocol.DEFAULT_NOTICE_MS), Protocol.parseInbound("""{"v":1,"type":"notice","text":"hello"}"""))
        assertEquals(60000, (Protocol.parseInbound("""{"v":1,"type":"notice","text":"x","ms":999999}""") as Inbound.Notice).ms)
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"status"}""") is Inbound.Invalid)
    }

    @Test
    fun aQuestionFromThePlannerAndItsAnswer() {
        assertEquals(
            Inbound.Ask("q1", "Send “On my way” to Sam?", 45000),
            Protocol.parseInbound("""{"v":1,"type":"ask","qid":"q1","text":"Send “On my way” to Sam?","ms":45000}"""),
        )
        assertEquals(Inbound.Ask("q2", "Go on?", 30000), Protocol.parseInbound("""{"v":1,"type":"ask","qid":"q2","text":"  Go on? "}"""))
        assertEquals(3000, (Protocol.parseInbound("""{"v":1,"type":"ask","qid":"q","text":"x","ms":1}""") as Inbound.Ask).ms)
        assertEquals(120000, (Protocol.parseInbound("""{"v":1,"type":"ask","qid":"q","text":"x","ms":9999999}""") as Inbound.Ask).ms)
        assertEquals(200, (Protocol.parseInbound("""{"v":1,"type":"ask","qid":"q","text":"${"x".repeat(900)}"}""") as Inbound.Ask).text.length)
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"ask","text":"x"}""") is Inbound.Invalid)
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"ask","qid":"q"}""") is Inbound.Invalid)
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"ask","qid":"q","text":"   "}""") is Inbound.Invalid)
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"ask","qid":"","text":"x"}""") is Inbound.Invalid)
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"ask","qid":"${"q".repeat(65)}","text":"x"}""") is Inbound.Invalid)

        assertEquals("""{"v":1,"type":"answer","qid":"q1","ok":true,"by":"user"}""", Protocol.answer("q1", true, "user"))
        assertEquals("""{"v":1,"type":"answer","qid":"q1","ok":false,"by":"timeout"}""", Protocol.answer("q1", false, "timeout"))
    }

    @Test
    fun whatTheBarSendsToTheController() {
        assertEquals("""{"v":1,"type":"user_text","text":"put the legend on the right","t_ns":42}""", Protocol.userText("put the legend on the right", 42))
        assertEquals("""{"v":1,"type":"user_voice","state":"start","t_ns":7}""", Protocol.userVoice("start", 7))
        assertEquals("""{"v":1,"type":"draw_closed","did":"d1","by":"user"}""", Protocol.drawClosed("d1", "user"))
        assertEquals("""{"v":1,"type":"draw_gone","did":"d1","why":"target_removed"}""", Protocol.drawGone("d1", "target_removed"))
        assertEquals("""{"v":1,"type":"reset_memory"}""", Protocol.resetMemory())
    }

    @Test
    fun helloCarriesCustomInstructionsOnlyWhenThereAreSome() {
        assertEquals(
            """{"v":1,"type":"hello","device":"Pixel","app":"0.2.0","w":1080,"h":2400,"token":"t"}""",
            Protocol.hello("Pixel", "0.2.0", 1080, 2400, "t"),
        )
        assertEquals(
            """{"v":1,"type":"hello","device":"Pixel","app":"0.2.0","w":1080,"h":2400,"token":"t","instructions":"always dark theme"}""",
            Protocol.hello("Pixel", "0.2.0", 1080, 2400, "t", "always dark theme"),
        )
    }

    @Test
    fun helloSaysWhenAnExecutorRunsOnThePhone() {
        assertEquals(
            """{"v":1,"type":"hello","device":"Pixel","app":"0.2.0","w":1080,"h":2400,"token":"t","executor":true}""",
            Protocol.hello("Pixel", "0.2.0", 1080, 2400, "t", executor = true),
        )
    }

    @Test
    fun theEndOfASubgoalIsReadAndPassedOnInItsOwnWords() {
        val m = Protocol.parseInbound("""{"v":1,"type":"exec_end","sg":"g4","result":"escalate","text":"no such switch here","steps":3,"more":"x"}""")
        assertEquals(Inbound.ExecEnd("g4", "escalate", "no such switch here", 3), m)
        m as Inbound.ExecEnd
        assertEquals(
            """{"v":1,"type":"exec_end","sg":"g4","result":"escalate","text":"no such switch here","steps":3}""",
            Protocol.execEnd(m.sg, m.result, m.text, m.steps),
        )
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"exec_end","sg":"g4","result":"won"}""") is Inbound.Invalid)
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"exec_end","sg":"g4"}""") is Inbound.Invalid)
        val long = Protocol.parseInbound("""{"v":1,"type":"exec_end","sg":"g4","result":"done","text":"${"x".repeat(900)}","steps":-4}""") as Inbound.ExecEnd
        assertEquals(Protocol.MAX_EXEC_TEXT, long.text.length)
        assertEquals(0, long.steps)
    }

    @Test
    fun aSubgoalCanBeTakenBack() {
        assertEquals(Inbound.SubgoalCancel("g4"), Protocol.parseInbound("""{"v":1,"type":"subgoal_cancel","sg":"g4"}"""))
        assertEquals(Inbound.SubgoalCancel(""), Protocol.parseInbound("""{"v":1,"type":"subgoal_cancel"}"""))
        assertEquals("""{"v":1,"type":"subgoal_cancel","sg":"g4"}""", Protocol.subgoalCancel("g4"))
    }
}
