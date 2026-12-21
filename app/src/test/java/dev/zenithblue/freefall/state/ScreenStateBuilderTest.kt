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
    fun capsAtTheTokenBudgetAndSetsTrunc() {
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
        // 201 nodes: first the 120 node cap, then the 900 token cap (docs/09 §1).
        assertTrue(built.state.n in 40..ScreenStateBuilder.MAX_NODES)
        assertTrue(StateBudget.screenTokens(built.state.pkg, built.state.nodes) <= StateBudget.MAX_TOKENS)
        assertTrue(built.state.trunc)
        // Interactive nodes win over plain text when capping.
        assertTrue(built.state.nodes.any { it.text == "OK" })
        assertEquals(built.state.n, built.handles.size)
    }

    @Test
    fun textIsCutAt60CharsAndLoadingIsDetected() {
        val root = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        root.add(RawNode(className = "android.widget.TextView", text = "x".repeat(300), top = 100, right = 500, bottom = 160))
        root.add(RawNode(className = "android.widget.TextView", text = "Please wait", top = 200, right = 500, bottom = 260))
        val state = Fixtures.build(ScreenStateBuilder(), root, pkg = "com.x", act = "com.x.Main").state
        assertEquals(60, state.nodes.first().text.length)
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
        assertEquals(0, state.nodes.single { it.role == "ime" }.window)
        assertEquals(1, state.nodes.single { it.rid == "search_action_bar" }.window)
        assertEquals(".Settings", state.act)
    }

    // ---- docs/09 §1: the smaller screen state -------------------------------------------

    @Test
    fun keyboardKeysAreNotEmittedOnlyOneKeyboardNode() {
        val built = ScreenStateBuilder().build(Fixtures.withKeyboard(Fixtures.settingsSearch()), 1, true, 0L) { 1L }
        val nodes = built.state.nodes
        val ime = nodes.single { it.role == "ime" }
        assertEquals("keyboard", ime.text)
        assertEquals("", ime.flags)
        assertEquals("", ime.rid)
        // It covers the keys, not the keyboard's full screen root window.
        assertEquals(listOf(0, Fixtures.KEYBOARD_TOP * 1000 / Fixtures.H, 1000), listOf(ime.x1, ime.y1, ime.x2))
        // No key made it into the state: not by text, not by description.
        val words = nodes.flatMap { listOf(it.text, it.desc) }.toSet()
        for (key in listOf("q", "w", "1", "2", "Shift", "Delete", "Space", "Emoji")) assertFalse("key $key", key in words)
        assertEquals(1, nodes.count { it.window == 0 })
        // The marker cannot be tapped: it has no handle.
        assertNull(built.handles[ime.id])
        assertTrue(built.state.ime)
        // The page is all there: the query field and the six results.
        assertEquals("wifi", nodes.single { it.role == "edit" }.text)
        assertEquals(6, nodes.count { it.text.contains("Network & internet") || it.text.startsWith("Wi-Fi") || it.text.startsWith("Turn on") })
    }

    @Test
    fun suggestionStripIsKeptOnlyWithUpToThreeWords() {
        fun words(vararg s: String) = ScreenStateBuilder()
            .build(Fixtures.withKeyboard(Fixtures.settingsSearch(), Fixtures.keyboard(s.toList())), 1, true, 0L) { 1L }
        val three = words("wifi", "wife", "wifi calling")
        val kept = three.state.nodes.filter { it.window == 0 && it.role != "ime" }
        assertEquals(listOf("wifi", "wife", "wifi calling"), kept.map { it.text })
        assertTrue(kept.all { 'c' in it.flags })
        assertTrue(three.handles.getValue(kept[0].id).clickable) // a suggestion can be tapped

        val five = words("wifi", "wife", "with", "will", "wild")
        assertEquals(1, five.state.nodes.count { it.window == 0 })
        assertEquals(1, words().state.nodes.count { it.window == 0 })
        // A notice in the strip is a sentence, not a suggested word.
        assertEquals(1, words("Suggest contact names? Touch for info.").state.nodes.count { it.window == 0 })
    }

    /**
     * docs/09 §1.5. The tree is a real one: Settings search with the keyboard open, taken with
     * `dump_raw` on the Android 14 emulator of the CI device job (AOSP keyboard, 1080x2400).
     * It is not the dump from the realme X2 Pro test, which is not in the repository.
     */
    @Test
    fun realDumpOfSettingsSearchWithKeyboardFitsTheBudget() {
        val json = javaClass.getResource("/dumps/settings_search_keyboard_emulator_api34.json")!!.readText()
        val snap = RawDump.toSnapshot(json)
        val keyboard = snap.windows.single { it.type == RawWindow.TYPE_INPUT_METHOD }
        var keys = 0
        fun count(n: RawNode) {
            if (n.className?.endsWith("Key") == true) keys++
            n.children.forEach { count(it) }
        }
        count(keyboard.root)
        assertEquals("the dump holds the whole keyboard", 33, keys)

        val state = ScreenStateBuilder().build(snap, 1, true, 0L) { 1L }.state
        val tokens = StateBudget.screenTokens(state.pkg, state.nodes)
        assertTrue("$tokens tokens", tokens <= StateBudget.MAX_TOKENS)
        assertTrue("$tokens tokens: this screen should be far below the cap", tokens <= 500)
        assertFalse(state.trunc)
        assertTrue(state.ime)

        val ime = state.nodes.single { it.role == "ime" }
        assertEquals("keyboard", ime.text)
        assertEquals(listOf(0, 625, 1000, 950), listOf(ime.x1, ime.y1, ime.x2, ime.y2))
        // Nothing else of the keyboard is in the state: no key, not the voice key, not its notice.
        assertEquals(listOf(ime), state.nodes.filter { it.window == ime.window })
        val labels = state.nodes.flatMap { listOf(it.text, it.desc) }.filter { it.isNotEmpty() }
        for (key in listOf("q", "w", "e", "Shift", "Delete", "Symbols", "Space", "Voice input")) assertFalse(key, key in labels)
        // The page itself is there: the field with what was typed, and results for it.
        assertEquals("wifi", state.nodes.single { 'e' in it.flags }.text)
        assertTrue(state.nodes.count { it.role != "ime" } >= 5)
        assertTrue(state.n <= 20)
    }

    @Test
    fun descriptionThatRepeatsTheTextIsDropped() {
        val root = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        root.add(RawNode(className = "android.widget.Button", text = "Search", desc = "search", top = 100, right = 500, bottom = 200, clickable = true))
        root.add(RawNode(className = "android.widget.Button", text = "Share", desc = "Share with nearby devices", top = 300, right = 500, bottom = 400, clickable = true))
        val row = RawNode(className = "android.widget.LinearLayout", desc = "Battery", top = 500, right = 1080, bottom = 690, clickable = true)
        row.add(RawNode(className = "android.widget.TextView", text = "Battery", top = 520, right = 500, bottom = 580))
        root.add(row)
        val nodes = Fixtures.build(ScreenStateBuilder(), root, pkg = "com.x", act = "com.x.Main").state.nodes
        assertEquals("", nodes.single { it.text == "Search" }.desc)
        assertEquals("Share with nearby devices", nodes.single { it.text == "Share" }.desc)
        assertTrue(ScreenStateBuilder.repeats("Battery", "Battery; 100%"))
        assertFalse(ScreenStateBuilder.repeats("Battery saver", "Battery; 100%"))
    }

    @Test
    fun offScreenNodesAndDuplicateContainersAreDropped() {
        val root = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        root.add(RawNode(className = "android.widget.TextView", text = "Below the screen", top = 2400, right = 500, bottom = 2460))
        root.add(RawNode(className = "android.widget.TextView", text = "Left of the screen", left = -600, top = 100, right = 0, bottom = 160))
        root.add(RawNode(className = "android.widget.TextView", text = "Half visible", top = 2380, right = 500, bottom = 2440))
        // A clickable wrapper around a clickable button of the same size: one target, not two.
        val wrapper = RawNode(className = "android.widget.FrameLayout", left = 100, top = 600, right = 500, bottom = 720, clickable = true)
        wrapper.add(RawNode(className = "android.widget.Button", text = "Install", left = 100, top = 600, right = 500, bottom = 720, clickable = true))
        root.add(wrapper)
        // Two scrolling containers of the same size: the inner one is kept.
        val outer = RawNode(className = "android.widget.ScrollView", top = 800, right = 1080, bottom = 2000, scrollable = true)
        val inner = RawNode(className = "androidx.recyclerview.widget.RecyclerView", rid = "com.x:id/list", top = 800, right = 1080, bottom = 2000, scrollable = true)
        outer.add(inner)
        root.add(outer)
        // A long-clickable wrapper around a child that is only clickable stays: it can do more.
        val more = RawNode(className = "android.widget.FrameLayout", left = 600, top = 600, right = 1000, bottom = 720, clickable = true, longClickable = true)
        more.add(RawNode(className = "android.widget.Button", text = "Open", left = 600, top = 600, right = 1000, bottom = 720, clickable = true))
        root.add(more)

        val built = Fixtures.build(ScreenStateBuilder(), root, pkg = "com.x", act = "com.x.Main")
        val nodes = built.state.nodes
        assertNull(nodes.firstOrNull { it.text == "Below the screen" })
        assertNull(nodes.firstOrNull { it.text == "Left of the screen" })
        assertEquals(1, nodes.count { it.text == "Half visible" })
        assertEquals(1, nodes.count { it.x1 == 93 && it.y1 == 250 }) // Install: the button, not its wrapper
        assertEquals("Install", nodes.single { it.x1 == 93 && it.y1 == 250 }.text)
        assertEquals(listOf("list"), nodes.filter { 's' in it.flags }.map { it.rid })
        assertEquals(2, nodes.count { it.x1 == 556 && it.y1 == 250 }) // Open and its long-clickable wrapper
        assertFalse(built.state.trunc) // dropping what says nothing is not truncation
        assertEquals(nodes.size, built.handles.size)
    }

    @Test
    fun theSafetyGateStillReadsEightyCharacters() {
        val label = "Pay now " + "x".repeat(200)
        val button = RawNode(className = "android.widget.Button", text = label, top = 100, right = 500, bottom = 200, clickable = true)
        assertEquals(80, ScreenStateBuilder.visibleLabel(button).length)
        assertEquals(60, ScreenStateBuilder.clean(label).length)
    }

    @Test
    fun settingsHomeIsUnder500TokensAndSearchWithKeyboardUnder900() {
        val home = Fixtures.build(ScreenStateBuilder(), Fixtures.settingsHome()).state
        val homeTokens = StateBudget.screenTokens(home.pkg, home.nodes)
        assertTrue("Settings home is $homeTokens tokens", homeTokens <= 500)
        assertFalse(home.trunc)

        val search = ScreenStateBuilder().build(Fixtures.withKeyboard(Fixtures.settingsSearch(8), Fixtures.keyboard(listOf("wifi", "wife", "with"))), 1, true, 0L) { 1L }.state
        val searchTokens = StateBudget.screenTokens(search.pkg, search.nodes)
        assertTrue("Settings search with the keyboard is $searchTokens tokens", searchTokens <= 500)
        assertFalse(search.trunc)
    }

    @Test
    fun aCrowdedScreenIsCutToTheTokenCap() {
        // A store front: 12 cards that can be tapped and 100 lines of text around them.
        val root = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        for (i in 0 until 12) {
            val card = RawNode(
                className = "android.widget.LinearLayout", desc = "App $i, rated 4.5 stars, 10 million downloads, contains ads and in-app purchases",
                left = (i % 3) * 360, top = 200 + (i / 3) * 300, right = (i % 3) * 360 + 340, bottom = 480 + (i / 3) * 300, clickable = true,
            )
            card.add(RawNode(className = "android.widget.TextView", text = "App number $i with a very long name that goes on and on past sixty characters", left = (i % 3) * 360, top = 400 + (i / 3) * 300, right = (i % 3) * 360 + 340, bottom = 460 + (i / 3) * 300))
            root.add(card)
        }
        for (i in 0 until 100) {
            root.add(
                RawNode(
                    className = "android.widget.TextView", text = "Line $i of a long description that nobody can act on, far below the cards",
                    left = 0, top = 1400 + i * 10, right = 1080, bottom = 1409 + i * 10,
                )
            )
        }
        val built = Fixtures.build(ScreenStateBuilder(), root, pkg = "com.android.vending", act = "com.android.vending.Main")
        val state = built.state
        val tokens = StateBudget.screenTokens(state.pkg, state.nodes)
        assertTrue("$tokens tokens", tokens <= StateBudget.MAX_TOKENS)
        assertTrue(state.trunc)
        // Everything that can be tapped is still there; text went first, the farthest lines before the nearest.
        assertEquals(12, state.nodes.count { 'c' in it.flags })
        val lines = state.nodes.filter { it.role == "txt" && it.text.startsWith("Line ") }.map { it.text.substringAfter("Line ").substringBefore(" ").toInt() }
        assertTrue("some text is kept", lines.isNotEmpty())
        assertEquals("the lines nearest to the cards are the ones kept", (0 until lines.size).toList(), lines)
        assertEquals(state.nodes.size, built.handles.size)
        // What the app counts is what goes on the wire.
        val wire = Protocol.state(state)
        val nodesJson = wire.substring(wire.indexOf("\"nodes\":[") + 9, wire.length - 2)
        assertEquals(nodesJson.length, state.nodes.sumOf { StateBudget.nodeChars(it) + 1 } - 1)
    }
}
