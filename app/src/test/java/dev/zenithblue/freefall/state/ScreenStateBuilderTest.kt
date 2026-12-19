package dev.zenithblue.freefall.state

import dev.zenithblue.freefall.net.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenStateBuilderTest {
    @Test
    fun settingsLikeFixtureFitsIn1500Bytes() {
        val built = Fixtures.build(ScreenStateBuilder(), Fixtures.settingsHome())
        val json = Protocol.state(built.state)
        val bytes = json.toByteArray(Charsets.UTF_8).size
        assertTrue("state is $bytes bytes: $json", bytes <= 1500)
        assertEquals(12, built.state.n) // search + list + 10 rows
    }

    @Test
    fun clickableRowFoldsItsTextsIntoOneNode() {
        val built = Fixtures.build(ScreenStateBuilder(), Fixtures.settingsHome())
        val display = built.state.nodes.single { it.text.startsWith("Display & touch") }
        assertEquals("btn", display.role)
        assertEquals("c", display.flags)
        assertEquals("Display & touch; Dark theme, font size, touch", display.text)
        assertEquals(listOf(0, 1000), listOf(display.x1, display.x2))
        // The title and summary are not sent as nodes of their own.
        assertNull(built.state.nodes.firstOrNull { it.text == "Display & touch" })
        // The id resolves to the clickable row, not to a text child.
        assertTrue(built.handles.getValue(display.id).clickable)
    }

    @Test
    fun rolesFlagsAndBoundsFollowTheProtocol() {
        val root = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        root.add(
            RawNode(
                className = "android.widget.EditText", rid = "com.x:id/query", text = "wifi",
                left = 108, top = 240, right = 972, bottom = 360, clickable = true, editable = true, focused = true,
            )
        )
        val row = RawNode(className = "android.widget.LinearLayout", top = 480, right = 1080, bottom = 640, clickable = true)
        row.add(RawNode(className = "android.widget.TextView", text = "Dark theme", left = 60, top = 500, right = 600, bottom = 560))
        row.add(
            RawNode(
                className = "android.widget.Switch", rid = "android:id/switch_widget",
                left = 880, top = 500, right = 1040, bottom = 600, checkable = true, checked = true, clickable = true,
            )
        )
        root.add(row)
        root.add(
            RawNode(
                className = "android.widget.Button", text = "Save", left = 0, top = 700, right = 540, bottom = 820,
                clickable = true, enabled = false,
            )
        )
        root.add(RawNode(className = "android.widget.TextView", text = "  Plain\n text  ", top = 900, right = 500, bottom = 960))
        root.add(RawNode(className = "android.widget.TextView", text = "Hidden", top = 1000, right = 500, bottom = 1060, visible = false))
        root.add(RawNode(className = "android.widget.TextView", text = "Zero area", top = 1100, right = 500, bottom = 1100))
        root.add(
            RawNode(
                className = "android.widget.EditText", text = "secret", top = 1200, right = 500, bottom = 1300,
                editable = true, password = true,
            )
        )

        val nodes = Fixtures.build(ScreenStateBuilder(), root, pkg = "com.x", act = "com.x.Main").state.nodes
        val edit = nodes.single { it.rid == "query" }
        assertEquals("edit", edit.role)
        assertEquals("ceF", edit.flags)
        assertEquals(listOf(100, 100, 900, 150), listOf(edit.x1, edit.y1, edit.x2, edit.y2))

        val sw = nodes.single { it.role == "sw" }
        assertEquals("ckK", sw.flags)
        assertEquals("Dark theme", sw.text) // label borrowed from its row

        assertEquals("cx", nodes.single { it.text == "Save" }.flags)
        assertEquals("txt", nodes.single { it.text == "Plain text" }.role)
        assertNull(nodes.firstOrNull { it.text == "Hidden" })
        assertNull(nodes.firstOrNull { it.text == "Zero area" })

        val pw = nodes.single { it.flags.contains('p') }
        assertEquals("", pw.text) // password text is never sent
        assertTrue(nodes.all { it.window == -1 })
    }

    @Test
    fun capsAt120NodesAndSetsTrunc() {
        val root = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        for (i in 0 until 200) {
            root.add(
                RawNode(
                    className = "android.widget.TextView", text = "item $i",
                    left = (i % 10) * 100, top = (i / 10) * 100, right = (i % 10) * 100 + 90, bottom = (i / 10) * 100 + 90,
                )
            )
        }
        root.add(RawNode(className = "android.widget.Button", text = "OK", left = 0, top = 2200, right = 50, bottom = 2250, clickable = true))
        val built = Fixtures.build(ScreenStateBuilder(), root, pkg = "com.x", act = "com.x.Main")
        assertEquals(120, built.state.n)
        assertTrue(built.state.trunc)
        // Interactive nodes win over plain text when capping.
        assertTrue(built.state.nodes.any { it.text == "OK" })
        assertEquals(120, built.handles.size)
    }

    @Test
    fun textIsCutAt80CharsAndLoadingIsDetected() {
        val root = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        root.add(RawNode(className = "android.widget.TextView", text = "x".repeat(300), top = 100, right = 500, bottom = 160))
        root.add(RawNode(className = "android.widget.TextView", text = "Please wait", top = 200, right = 500, bottom = 260))
        val state = Fixtures.build(ScreenStateBuilder(), root, pkg = "com.x", act = "com.x.Main").state
        assertEquals(80, state.nodes.first().text.length)
        assertTrue(state.loading)
        assertFalse(Fixtures.build(ScreenStateBuilder(), Fixtures.settingsHome()).state.loading)

        val spinner = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        spinner.add(RawNode(className = "android.widget.ProgressBar", top = 100, right = 100, bottom = 200, indeterminateProgress = true))
        assertTrue(Fixtures.build(ScreenStateBuilder(), spinner, pkg = "com.x", act = "com.x.Main").state.loading)
    }

    @Test
    fun secondWindowGetsAWindowIndex() {
        val app = Fixtures.settingsHome()
        val ime = RawNode(className = "android.widget.FrameLayout", top = 1600, right = 1080, bottom = 2400)
        ime.add(RawNode(className = "android.widget.Button", desc = "Enter", left = 900, top = 2200, right = 1080, bottom = 2400, clickable = true, pkg = null))
        val snap = Snapshot(
            windows = listOf(
                RawWindow(ime, "com.google.android.inputmethod.latin", RawWindow.TYPE_INPUT_METHOD),
                RawWindow(app, Fixtures.PKG, RawWindow.TYPE_APPLICATION, true),
            ),
            pkg = Fixtures.PKG, activity = Fixtures.ACT, screenW = Fixtures.W, screenH = Fixtures.H, imeVisible = true,
        )
        val state = ScreenStateBuilder().build(snap, 1, true, 0L) { 1L }.state
        assertTrue(state.ime)
        assertEquals(0, state.nodes.single { it.desc == "Enter" }.window)
        assertEquals(1, state.nodes.single { it.rid == "search_action_bar" }.window)
        assertEquals(".Settings", state.act)
    }
}
