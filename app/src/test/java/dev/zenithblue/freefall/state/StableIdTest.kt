package dev.zenithblue.freefall.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StableIdTest {
    private fun idsByText(b: BuiltState): Map<String, String> = b.state.nodes.associate { it.text to it.id }

    @Test
    fun sameHierarchyBuiltTwiceGivesIdenticalIds() {
        val builder = ScreenStateBuilder()
        val a = Fixtures.build(builder, Fixtures.settingsHome(), seq = 1)
        val b = Fixtures.build(builder, Fixtures.settingsHome(), seq = 2)
        assertEquals(a.state.nodes.map { it.id }, b.state.nodes.map { it.id })
        assertEquals(a.state.nodes, b.state.nodes)
    }

    @Test
    fun idsAreUniqueWithinAState() {
        val a = Fixtures.build(ScreenStateBuilder(), Fixtures.settingsHome())
        val ids = a.state.nodes.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.all { Regex("e[1-9][0-9]*").matches(it) })
    }

    @Test
    fun insertingANodeAtTheTopLeavesExistingIdsUnchanged() {
        val builder = ScreenStateBuilder()
        val before = idsByText(Fixtures.build(builder, Fixtures.settingsHome(), seq = 1))
        // The banner pushes every row 160 px down, as a real insert would.
        val after = idsByText(Fixtures.build(builder, Fixtures.settingsHome(banner = "Finish setting up"), seq = 2))
        for ((text, id) in before) assertEquals("id of '$text'", id, after[text])
        val bannerId = after.getValue("Finish setting up")
        assertFalse(before.values.contains(bannerId))
    }

    @Test
    fun identicalElementsGetDifferentIdsAndKeepThem() {
        fun screen(): RawNode {
            val root = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
            for (i in 0 until 3) {
                root.add(
                    RawNode(
                        className = "android.widget.ImageButton", rid = "com.x:id/delete", desc = "Delete",
                        left = 900, top = 300 + i * 200, right = 1040, bottom = 440 + i * 200, clickable = true,
                    )
                )
            }
            return root
        }
        val builder = ScreenStateBuilder()
        val a = Fixtures.build(builder, screen(), pkg = "com.x", act = "com.x.Main")
        val b = Fixtures.build(builder, screen(), pkg = "com.x", act = "com.x.Main")
        assertEquals(3, a.state.nodes.map { it.id }.toSet().size)
        assertEquals(a.state.nodes.map { it.id }, b.state.nodes.map { it.id })
    }

    @Test
    fun idsSurviveGoingToAnotherActivityAndBack() {
        val builder = ScreenStateBuilder()
        val home1 = idsByText(Fixtures.build(builder, Fixtures.settingsHome(), seq = 1))
        val sub = RawNode(className = "android.widget.FrameLayout", right = 1080, bottom = 2400)
        sub.add(Fixtures.row("Dark theme", "Off", 400))
        Fixtures.build(builder, sub, seq = 2, act = "com.android.settings.SubSettings")
        val home2 = idsByText(Fixtures.build(builder, Fixtures.settingsHome(), seq = 3))
        assertEquals(home1, home2)
    }

    @Test
    fun packageChangeResetsTheIdSpace() {
        val gen = StableIdGen()
        val first = gen.begin("a.b", "Main").idFor(null, "x", "android.widget.Button", "OK", 0, 0, 10, 10)
        gen.begin("c.d", "Main").idFor(null, "y", "android.widget.Button", "Other", 0, 0, 10, 10)
        // Back in a.b the cache is gone, so numbering restarts; the id is still well formed.
        val again = gen.begin("a.b", "Main").idFor(null, "x", "android.widget.Button", "OK", 0, 0, 10, 10)
        assertEquals("e1", first)
        assertEquals("e1", again)
    }

    @Test
    fun lruEvictsTheOldestKeys() {
        val gen = StableIdGen(capacity = 3)
        val s1 = gen.begin("p", "A")
        val a = s1.idFor(null, "a", "C", "", 0, 0, 1, 1)
        s1.idFor(null, "b", "C", "", 0, 0, 1, 1)
        s1.idFor(null, "c", "C", "", 0, 0, 1, 1)
        s1.idFor(null, "d", "C", "", 0, 0, 1, 1) // evicts "a"
        val a2 = gen.begin("p", "A").idFor(null, "a", "C", "", 0, 0, 1, 1)
        assertNotEquals(a, a2)
    }

    @Test
    fun unlabeledNodesAreToldApartByPosition() {
        val s = StableIdGen().begin("p", "A")
        val top = s.idFor(null, "", "android.view.View", "", 0, 0, 100, 100)
        val bottom = s.idFor(null, "", "android.view.View", "", 0, 800, 100, 900)
        assertNotEquals(top, bottom)
        val s2 = StableIdGen().begin("p", "A")
        // Different order of discovery, same positions: the ids follow the position.
        val gen = StableIdGen()
        val first = gen.begin("p", "A")
        val t1 = first.idFor(null, "", "android.view.View", "", 0, 0, 100, 100)
        val b1 = first.idFor(null, "", "android.view.View", "", 0, 800, 100, 900)
        val second = gen.begin("p", "A")
        val b2 = second.idFor(null, "", "android.view.View", "", 0, 800, 100, 900)
        val t2 = second.idFor(null, "", "android.view.View", "", 0, 0, 100, 100)
        assertEquals(t1, t2)
        assertEquals(b1, b2)
        assertEquals("e1", s2.idFor(null, "", "android.view.View", "", 0, 0, 100, 100))
    }

    /**
     * Seen on the emulator (run 51233135538): after "back" a window was listed before it had
     * content, the state of that moment had no package, and the Settings rows came back with
     * other ids than they had a second earlier.
     */
    @Test
    fun aMomentWithoutAnAppDoesNotRenumberTheApp() {
        val builder = ScreenStateBuilder()
        val before = idsByText(Fixtures.build(builder, Fixtures.settingsHome(banner = "Finish setting up"), seq = 1))
        val empty = builder.build(Snapshot(emptyList(), "", "", Fixtures.W, Fixtures.H), 2, true, 100L) { 200L }
        assertTrue(empty.state.nodes.isEmpty())
        // The same screen without its first row: numbered afresh, every row would be one lower.
        val after = idsByText(Fixtures.build(builder, Fixtures.settingsHome(), seq = 3))
        assertTrue(after.size >= 10)
        for ((text, id) in after) assertEquals("id of '$text'", before[text], id)
    }

    @Test
    fun anotherAppStillStartsTheIdsAgain() {
        val builder = ScreenStateBuilder()
        val first = Fixtures.build(builder, Fixtures.settingsHome(banner = "Finish setting up"), seq = 1)
        Fixtures.build(builder, Fixtures.settingsHome(), seq = 2, pkg = "com.example.other", act = "com.example.other.Main")
        val again = Fixtures.build(builder, Fixtures.settingsHome(), seq = 3)
        assertNotEquals(idsByText(first)["Network & internet; Mobile, Wi-Fi, hotspot"], null)
        assertEquals("e1", again.state.nodes.first().id)
    }
}
