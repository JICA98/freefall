package dev.zenithblue.freefall.act

import dev.zenithblue.freefall.net.Inbound
import dev.zenithblue.freefall.net.Protocol
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ActionParserTest {
    private fun parse(json: String): Action = ActionParser.parse(Json.parseToJsonElement(json))

    private fun assertBad(json: String) {
        try {
            val a = parse(json)
            fail("expected bad_action for $json but got $a")
        } catch (e: BadActionException) {
            // expected
        }
    }

    @Test
    fun openAppTakesAPackageNameOrAnAppName() {
        assertEquals(Action.OpenApp("com.android.settings"), parse("""{"open_app":"com.android.settings"}"""))
        // What the executor model writes: the name on the launcher, looked up when it runs.
        assertEquals(Action.OpenApp("", "Gmail"), parse("""{"open_app":"Gmail"}"""))
        assertEquals(Action.OpenApp("", "Google Maps"), parse("""{"open_app":" Google Maps "}"""))
        assertEquals(Action.OpenApp("", "Calculadora"), parse("""{"open_app":"Calculadora"}"""))
        // A name that looks like a package stays a package; the dispatcher tries it as a name
        // when no such package is installed.
        assertEquals(Action.OpenApp("Booking.com"), parse("""{"open_app":"Booking.com"}"""))
    }

    @Test
    fun everyFormInTheProtocolParses() {
        assertEquals(Action.Tap(Target.Id("e14")), parse("""{"tap":"e14"}"""))
        assertEquals(Action.Tap(Target.Point(500, 620)), parse("""{"tap":{"x":500,"y":620}}"""))
        assertEquals(Action.LongPress(Target.Id("e14")), parse("""{"long_press":"e14"}"""))
        assertEquals(Action.LongPress(Target.Point(1, 2)), parse("""{"long_press":{"x":1,"y":2}}"""))
        assertEquals(Action.Type("e3", "hello", false), parse("""{"type":{"id":"e3","text":"hello","submit":false}}"""))
        assertEquals(Action.Type(null, "wifi", true), parse("""{"type":{"text":"wifi","submit":true}}"""))
        assertEquals(Action.Type("e3", "", false), parse("""{"type":{"id":"e3","text":""}}"""))
        assertEquals(Action.Scroll("e20", Dir.DOWN), parse("""{"scroll":{"id":"e20","dir":"down"}}"""))
        assertEquals(Action.Scroll(null, Dir.LEFT), parse("""{"scroll":{"dir":"left"}}"""))
        assertEquals(
            Action.Swipe(500, 800, 500, 200, 250),
            parse("""{"swipe":{"x1":500,"y1":800,"x2":500,"y2":200,"ms":250}}"""),
        )
        for (k in listOf("back", "home", "recents", "notifications", "quick_settings", "enter")) {
            assertEquals(k, (parse("""{"key":"$k"}""") as Action.Key).key.wire)
        }
        assertEquals(Action.OpenApp("com.android.settings"), parse("""{"open_app":"com.android.settings"}"""))
        assertEquals(Action.OpenUrl("https://example.com"), parse("""{"open_url":"https://example.com"}"""))
        assertEquals(Action.WaitMs(500), parse("""{"wait":{"ms":500}}"""))
        assertEquals(Action.WaitStable, parse("""{"wait":{"until":"stable"}}"""))
        assertEquals(Action.Done("Dark theme is off"), parse("""{"done":"Dark theme is off"}"""))
        assertEquals(Action.Escalate("two matching Send buttons"), parse("""{"escalate":"two matching Send buttons"}"""))
    }

    @Test
    fun unknownOrMultiKeyObjectsAreBadActions() {
        assertBad("""{"fly":"e1"}""")
        assertBad("""{"tap":"e1","key":"back"}""")
        assertBad("""{}""")
        assertBad("""["tap","e1"]""")
        assertBad(""""tap"""")
    }

    @Test
    fun valuesAreCheckedStrictly() {
        assertBad("""{"tap":"14"}""")
        assertBad("""{"tap":"e0"}""")
        assertBad("""{"tap":14}""")
        assertBad("""{"tap":{"x":500}}""")
        assertBad("""{"tap":{"x":500,"y":1001}}""")
        assertBad("""{"tap":{"x":500,"y":620,"z":1}}""")
        assertBad("""{"tap":{"x":"500","y":620}}""")
        assertBad("""{"tap":{"x":1.5,"y":620}}""")
        assertBad("""{"type":{"id":"e3"}}""")
        assertBad("""{"type":{"text":"a","submit":"true"}}""")
        assertBad("""{"type":{"text":"a","extra":1}}""")
        assertBad("""{"type":"hello"}""")
        assertBad("""{"scroll":{"dir":"sideways"}}""")
        assertBad("""{"scroll":{"id":"e1"}}""")
        assertBad("""{"swipe":{"x1":0,"y1":0,"x2":10}}""")
        assertBad("""{"swipe":{"x1":0,"y1":0,"x2":10,"y2":10,"ms":0}}""")
        assertBad("""{"key":"power"}""")
        assertBad("""{"open_app":""}""")
        assertBad("""{"open_app":"   "}""")
        assertBad("""{"open_app":"Line\nbreak"}""")
        assertBad("""{"open_app":"${"x".repeat(81)}"}""")
        assertBad("""{"open_app":42}""")
        assertBad("""{"open_app":{"name":"Gmail"}}""")
        assertBad("""{"open_url":"file:///sdcard/x"}""")
        assertBad("""{"open_url":"javascript:alert(1)"}""")
        assertBad("""{"open_url":"intent://x#Intent;end"}""")
        assertBad("""{"wait":{"ms":5001}}""")
        assertBad("""{"wait":{"ms":100,"until":"stable"}}""")
        assertBad("""{"wait":{"until":"idle"}}""")
        assertBad("""{"wait":500}""")
        assertBad("""{"done":1}""")
        assertBad("""{"tap":null}""")
    }

    @Test
    fun batchLimits() {
        val one = """{"key":"back"}"""
        assertEquals(8, ActionParser.parseBatch(Json.parseToJsonElement("[" + List(8) { one }.joinToString(",") + "]")).size)
        try {
            ActionParser.parseBatch(Json.parseToJsonElement("[" + List(9) { one }.joinToString(",") + "]"))
            fail("9 actions must be rejected")
        } catch (e: BadActionException) {
            // expected
        }
        try {
            ActionParser.parseBatch(Json.parseToJsonElement("[]"))
            fail("empty batch must be rejected")
        } catch (e: BadActionException) {
            // expected
        }
    }

    @Test
    fun inboundMessagesParse() {
        val act = Protocol.parseInbound(
            """{"v":1,"type":"act","aid":"a17","seq":42,"actions":[{"tap":"e14"},{"type":{"id":"e3","text":"wifi","submit":true}},{"key":"back"}]}"""
        ) as Inbound.Act
        assertEquals("a17", act.aid)
        assertEquals(42L, act.seq)
        assertEquals(3, act.actions.size)

        val bad = Protocol.parseInbound("""{"v":1,"type":"act","aid":"a18","actions":[{"tap":"e14"},{"nope":1}]}""")
        assertTrue(bad is Inbound.BadAct)
        assertEquals("a18", (bad as Inbound.BadAct).aid)

        assertEquals(Inbound.GetState, Protocol.parseInbound("""{"v":1,"type":"get_state"}"""))
        assertEquals(Inbound.GetFrame("f3", 672), Protocol.parseInbound("""{"v":1,"type":"get_frame","req":"f3","max_side":672}"""))
        assertEquals(Inbound.GetFrame("f4", 672), Protocol.parseInbound("""{"v":1,"type":"get_frame","req":"f4"}"""))
        assertEquals(Inbound.Highlight("e9", 800), Protocol.parseInbound("""{"v":1,"type":"highlight","id":"e9","ms":800}"""))
        assertEquals(Inbound.Say("Turning off dark theme"), Protocol.parseInbound("""{"v":1,"type":"say","text":"Turning off dark theme"}"""))
        assertEquals(Inbound.Confirm("a18", 0, true), Protocol.parseInbound("""{"v":1,"type":"confirm","aid":"a18","i":0,"ok":true}"""))
        assertEquals(Inbound.Resume, Protocol.parseInbound("""{"v":1,"type":"resume"}"""))
        assertEquals(Inbound.Stop, Protocol.parseInbound("""{"v":1,"type":"stop"}"""))
        assertEquals(
            Inbound.BenchStart("native", 30, "remote"),
            Protocol.parseInbound("""{"v":1,"type":"bench_start","variant":"native","n":30,"mode":"remote"}"""),
        )
        // debounce_ms is optional and clamped to what the event buffer accepts.
        assertEquals(
            Inbound.BenchStart("webview", 5, "local", 30),
            Protocol.parseInbound("""{"v":1,"type":"bench_start","variant":"webview","n":5,"mode":"local","debounce_ms":10}"""),
        )
        assertTrue(Protocol.parseInbound("""{"v":2,"type":"resume"}""") is Inbound.Invalid)
        assertTrue(Protocol.parseInbound("""{"v":1,"type":"dance"}""") is Inbound.Invalid)
        assertTrue(Protocol.parseInbound("not json") is Inbound.Invalid)
        assertTrue(Protocol.parseInbound("[1,2]") is Inbound.Invalid)
    }
}
