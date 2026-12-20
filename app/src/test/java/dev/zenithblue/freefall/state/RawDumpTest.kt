package dev.zenithblue.freefall.state

import dev.zenithblue.freefall.net.Inbound
import dev.zenithblue.freefall.net.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RawDumpTest {
    @Test
    fun aDumpBuildsTheSameStateAsTheTreeItCameFrom() {
        val snap = Fixtures.withKeyboard(Fixtures.settingsSearch(), Fixtures.keyboard(listOf("wifi", "wife")))
        val built = ScreenStateBuilder().build(snap, 1, true, 0L) { 1L }
        val json = RawDump.toJson(built).toString()
        val again = ScreenStateBuilder().build(RawDump.toSnapshot(json), 1, true, 0L) { 1L }
        assertEquals(built.state.nodes, again.state.nodes)
        assertEquals(built.state.ime, again.state.ime)
        assertEquals(2, RawDump.toSnapshot(json).windows.size)
        assertEquals(RawWindow.TYPE_INPUT_METHOD, RawDump.toSnapshot(json).windows[0].type)
    }

    @Test
    fun flagsSurviveAndPasswordTextIsNeverWritten() {
        val root = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        root.add(
            RawNode(
                className = "android.widget.EditText", rid = "com.x:id/pw", text = "hunter2", desc = "Password",
                left = 1, top = 2, right = 300, bottom = 400, clickable = true, longClickable = true, editable = true,
                focusable = true, focused = true, password = true,
            )
        )
        root.add(
            RawNode(
                className = "android.widget.Switch", text = "Wi-Fi", top = 500, right = 100, bottom = 600, checkable = true, checked = true,
                enabled = false, scrollable = true, visible = false, indeterminateProgress = true, webView = true, pkg = "com.other",
            )
        )
        val built = Fixtures.build(ScreenStateBuilder(), root, pkg = "com.x", act = "com.x.Main")
        val json = RawDump.toJson(built).toString()
        assertFalse(json.contains("hunter2"))
        val back = RawDump.toSnapshot(json).windows.single().root
        val pw = back.children[0]
        assertEquals(null, pw.text)
        assertEquals("Password", pw.desc)
        assertEquals(listOf(1, 2, 300, 400), listOf(pw.left, pw.top, pw.right, pw.bottom))
        assertTrue(pw.clickable && pw.longClickable && pw.editable && pw.focusable && pw.focused && pw.password && pw.enabled && pw.visible)
        assertFalse(pw.checkable || pw.checked || pw.scrollable || pw.webView)
        val sw = back.children[1]
        assertTrue(sw.checkable && sw.checked && sw.scrollable && sw.indeterminateProgress && sw.webView)
        assertFalse(sw.enabled || sw.visible || sw.clickable)
        assertEquals("com.other", sw.pkg)
        assertEquals(back, sw.parent)
    }

    @Test
    fun dumpRawIsAMessageOfItsOwn() {
        assertEquals(Inbound.DumpRaw, Protocol.parseInbound("""{"v":1,"type":"dump_raw"}"""))
        val built = Fixtures.build(ScreenStateBuilder(), Fixtures.settingsHome())
        val msg = Protocol.raw(built.state.seq, RawDump.toJson(built))
        assertTrue(msg.startsWith("""{"v":1,"type":"raw","seq":1,"dump":{"pkg":"com.android.settings""""))
    }
}
