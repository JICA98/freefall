package dev.zenithblue.freefall.safety

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.KeyName
import dev.zenithblue.freefall.act.Target
import dev.zenithblue.freefall.state.RawNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGateT1Test {
    private val gate = SafetyGateT1()
    private val tap = Action.Tap(Target.Id("e1"))

    private fun button(text: String? = null, desc: String? = null, top: Int = 100) = RawNode(
        className = "android.widget.Button", text = text, desc = desc,
        left = 800, top = top, right = 1000, bottom = top + 100, clickable = true,
    )

    private fun confirmReason(v: Verdict): String = (v as Verdict.Confirm).reason

    @Test
    fun sendPayNowAndDeleteNeedConfirmation() {
        assertEquals("send", confirmReason(gate.check(tap, button("Send"), "com.x")))
        assertEquals("pay", confirmReason(gate.check(tap, button("Pay now"), "com.x")))
        assertEquals("delete", confirmReason(gate.check(tap, button("Delete"), "com.x")))
        assertEquals("delete", confirmReason(gate.check(tap, button(desc = "DELETE"), "com.x")))
        assertEquals("place order", confirmReason(gate.check(tap, button("Place order"), "com.x")))
        assertEquals("send", confirmReason(gate.check(Action.LongPress(Target.Id("e1")), button("Send"), "com.x")))
    }

    @Test
    fun displayAndOtherPlainLabelsAreAllowed() {
        assertEquals(Verdict.Allow, gate.check(tap, button("Display"), "com.x"))
        assertEquals(Verdict.Allow, gate.check(tap, button("Display & touch"), "com.x"))
        assertEquals(Verdict.Allow, gate.check(tap, button("Recall"), "com.x")) // contains "call" but is another word
        assertEquals(Verdict.Allow, gate.check(tap, button("Reorder list"), "com.x"))
        assertEquals(Verdict.Allow, gate.check(tap, button("Postpone"), "com.x"))
        assertEquals(Verdict.Allow, gate.check(tap, null, "com.x"))
    }

    @Test
    fun passwordFieldIsBlocked() {
        val pw = RawNode(className = "android.widget.EditText", right = 500, bottom = 100, editable = true, password = true)
        val v = gate.check(Action.Type("e1", "hunter2", false), pw, "com.x")
        assertEquals(Verdict.Block("password"), v)
        val plain = RawNode(className = "android.widget.EditText", right = 500, bottom = 100, editable = true)
        assertEquals(Verdict.Allow, gate.check(Action.Type("e1", "hello", false), plain, "com.x"))
    }

    @Test
    fun ancestorsAndSameRowSiblingsCount() {
        // An icon with no label inside a row whose other child says "Delete".
        val row = RawNode(className = "android.widget.LinearLayout", top = 100, right = 1080, bottom = 200)
        val label = RawNode(className = "android.widget.TextView", text = "Delete account", top = 110, right = 700, bottom = 190)
        val icon = RawNode(className = "android.widget.ImageView", left = 900, top = 110, right = 1000, bottom = 190, clickable = true)
        row.add(label).add(icon)
        assertEquals("delete", confirmReason(gate.check(tap, icon, "com.x")))

        // A sibling in another row does not count.
        val column = RawNode(className = "android.widget.LinearLayout", right = 1080, bottom = 600)
        val far = RawNode(className = "android.widget.TextView", text = "Delete", top = 400, right = 700, bottom = 480)
        val ok = RawNode(className = "android.widget.Button", text = "Open", top = 100, right = 700, bottom = 180, clickable = true)
        column.add(ok).add(far)
        assertEquals(Verdict.Allow, gate.check(tap, ok, "com.x"))

        // An ancestor's own label counts.
        val group = RawNode(className = "android.view.ViewGroup", desc = "Share", right = 1080, bottom = 300)
        val child = RawNode(className = "android.widget.ImageView", left = 10, top = 10, right = 90, bottom = 90, clickable = true)
        group.add(child)
        assertEquals("share", confirmReason(gate.check(tap, child, "com.x")))

        // A clickable row is judged by the texts inside it.
        val buyRow = RawNode(className = "android.widget.LinearLayout", right = 1080, bottom = 160, clickable = true)
        buyRow.add(RawNode(className = "android.widget.TextView", text = "Buy now", left = 20, top = 20, right = 400, bottom = 100))
        assertEquals("buy", confirmReason(gate.check(tap, buyRow, "com.x")))
    }

    @Test
    fun typingIsOnlyGatedWhenItSubmits() {
        val row = RawNode(className = "android.widget.LinearLayout", top = 2000, right = 1080, bottom = 2120)
        val field = RawNode(className = "android.widget.EditText", text = "Message", top = 2010, right = 880, bottom = 2110, editable = true)
        val send = RawNode(className = "android.widget.ImageButton", desc = "Send", left = 900, top = 2010, right = 1060, bottom = 2110, clickable = true)
        row.add(field).add(send)
        assertEquals(Verdict.Allow, gate.check(Action.Type("e1", "hi", false), field, "com.x"))
        assertEquals("send", confirmReason(gate.check(Action.Type("e1", "hi", true), field, "com.x")))
        assertEquals("send", confirmReason(gate.check(Action.Key(KeyName.ENTER), field, "com.x")))
        assertEquals(Verdict.Allow, gate.check(Action.Key(KeyName.BACK), field, "com.x"))
    }

    @Test
    fun actionsWithoutDeviceEffectAreAlwaysAllowed() {
        assertEquals(Verdict.Allow, gate.check(Action.WaitMs(100), button("Send"), "com.x"))
        assertEquals(Verdict.Allow, gate.check(Action.Done("ok"), null, "com.x"))
    }

    @Test
    fun denylistedPackageIsBlockedButTheAgentCanLeave() {
        val g = SafetyGateT1(denylist = { setOf("com.bank") })
        assertEquals(Verdict.Block("denylist"), g.check(tap, button("Display"), "com.bank"))
        assertEquals(Verdict.Block("denylist"), g.check(Action.Swipe(1, 1, 2, 2, 100), null, "com.bank"))
        assertEquals(Verdict.Block("denylist"), g.check(Action.OpenApp("com.bank"), null, "com.x"))
        // An app opened by name is checked by the package the name was looked up to.
        assertEquals(Verdict.Block("denylist"), g.check(Action.OpenApp("com.bank", "My Bank", ".Main"), null, "com.x"))
        assertEquals(Verdict.Allow, g.check(Action.OpenApp("com.mail", "Mail", ".Main"), null, "com.x"))
        assertEquals(Verdict.Allow, g.check(Action.Key(KeyName.HOME), null, "com.bank"))
        assertEquals(Verdict.Allow, g.check(tap, button("Display"), "com.x"))
    }

    @Test
    fun rulesComeFromJson() {
        val rules = SafetyRules.parse("""{"version":1,"confirm":["Launch"]}""")
        val g = SafetyGateT1(rules)
        assertEquals("launch", confirmReason(g.check(tap, button("Launch rocket"), "com.x")))
        assertEquals(Verdict.Allow, g.check(tap, button("Send"), "com.x"))
        assertTrue(SafetyRules.parse("broken").confirmWords.contains("send"))
        assertEquals(SafetyRules.DEFAULT_WORDS.toSet(), SafetyRules.DEFAULT.confirmWords.toSet())
    }
}
