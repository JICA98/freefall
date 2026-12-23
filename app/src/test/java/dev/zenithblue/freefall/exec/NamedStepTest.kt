package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.state.RawDump
import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.ScreenStateBuilder
import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Steps that name their thing, carried out without the model. The screens named "real" are the
 * accessibility trees of `app/src/test/resources/dumps/tour`, taken on the CI emulator.
 */
class NamedStepTest {
    private val dumps = sequenceOf(File("src/test/resources/dumps"), File("app/src/test/resources/dumps")).first { it.isDirectory }

    private fun real(name: String): ScreenState {
        val tree = File(dumps, "tour").listFiles()!!.first { it.name.endsWith("-$name.json") }
        return ScreenStateBuilder().build(RawDump.toSnapshot(tree.readText(Charsets.UTF_8)), 1, true, 0L) { 1L }.state
    }

    private fun screen(vararg nodes: UiNode, seq: Long = 1) =
        ScreenState(seq, "com.example", ".Main", false, 0, true, false, false, 0L, 1L, nodes.toList())

    private fun row(id: String, text: String, top: Int, flags: String = "c", role: String = "btn", desc: String = "") =
        UiNode(id, role, text, desc, "", 0, top, 1000, top + 80, flags)

    private val list = UiNode("e1", "list", "", "", "list", 0, 100, 1000, 1000, "s")

    private fun step(text: String): NamedStep = NamedStep.parse(text) ?: throw AssertionError("“$text” was not understood")

    private fun acts(d: NamedStep.Decision): JsonArray = (d as? NamedStep.Decision.Act)?.actions ?: throw AssertionError("expected actions, got ${d::class.simpleName}")

    private fun tapped(d: NamedStep.Decision): String = acts(d)[0].jsonObject["tap"]!!.jsonPrimitive.content

    private fun scrolled(d: NamedStep.Decision): String = acts(d)[0].jsonObject["scroll"]!!.jsonObject["dir"]!!.jsonPrimitive.content

    private fun node(s: ScreenState, id: String): UiNode = s.nodes.first { it.id == id }

    @Test
    fun whatIsUnderstoodAndWhatIsLeftToTheModel() {
        fun names(text: String) = NamedStep.parse(text)?.let { "${it.kind} ${it.names} ${if (it.kind == NamedStep.Kind.SET) it.on else ""}".trim() }
        assertEquals("TAP [display]", names("Open Display"))
        assertEquals("TAP [display settings, display]", names("open the Display settings."))
        assertEquals("TAP [network and internet]", names("Tap on \"Network & internet\""))
        assertEquals("TAP [wi fi option, wi fi]", names("Select the Wi‑Fi option"))
        assertEquals("TAP [sound and vibration]", names("Go to Sound and vibration"))
        assertEquals("SET [dark theme] true", names("Turn on Dark theme"))
        assertEquals("SET [dark theme] false", names("Turn Dark theme off"))
        assertEquals("SET [bluetooth] true", names("Enable Bluetooth"))
        assertEquals("SET [battery percentage switch, battery percentage] false", names("Disable the Battery percentage switch"))
        assertEquals("FIND [about phone]", names("Scroll down to About phone"))
        assertEquals("FIND [system]", names("Find System"))
        // Keys, apps, typing, and steps of more than one part are the model's.
        for (text in listOf(
            "Press back", "Go to the home screen", "Open the Settings app", "Type wifi into the search field", "Scroll down",
            "Open Display and turn on Dark theme", "Open Display, then tap Dark theme", "Go back", "Check for a system update",
            "Clear all notifications", "", "Open " + "x".repeat(80),
        )) assertNull(text, NamedStep.parse(text))
    }

    @Test
    fun aRowOnTheRealSettingsScreenIsTapped() {
        val home = real("settings-home")
        for (text in listOf("Open Network & internet", "Open Network and internet", "Tap the Network & internet option")) {
            assertTrue(text, node(home, tapped(step(text).next(home))).text.startsWith("Network & internet;"))
        }
        val network = real("settings-network")
        assertTrue(node(network, tapped(step("Open Internet").next(network))).text.startsWith("Internet;"))
    }

    /** The case of DEVIATIONS item 91: v5 answers "back" here, v2 scrolled. */
    @Test
    fun aRowBelowTheFoldOfTheRealSettingsScreenIsScrolledToAndThenTapped() {
        val display = step("Open Display")
        assertEquals("down", scrolled(display.next(real("settings-home"))))
        val further = real("settings-home-scrolled")
        assertTrue(node(further, tapped(display.next(further))).text.startsWith("Display;"))
        // The tap brought another screen: the step is finished.
        assertEquals(NamedStep.Decision.Done, display.next(real("settings-display")))
        assertEquals(3, display.decisions)
    }

    @Test
    fun aSwitchOnTheRealDisplayScreenIsTurnedOnAndCheckedAfterwards() {
        val page = real("settings-display")
        val on = step("Turn on Dark theme")
        val id = tapped(on.next(page))
        assertEquals("sw", node(page, id).role)
        assertEquals("Dark theme", node(page, id).desc)
        // The same screen with the switch on.
        val after = page.copy(seq = 2, nodes = page.nodes.map { if (it.id == id) it.copy(flags = it.flags + "K") else it })
        assertEquals(NamedStep.Decision.Done, on.next(after))
        // Asked again on that screen, there is nothing to tap; and off is one tap.
        assertEquals(NamedStep.Decision.Done, step("Enable Dark theme").next(after))
        assertEquals(id, tapped(step("Turn off Dark theme").next(after)))
        // "Open Dark theme" is the row, not its switch.
        assertTrue(node(page, tapped(step("Open Dark theme").next(page))).text.startsWith("Dark theme;"))
    }

    @Test
    fun aSwitchThatDoesNotMoveIsGivenUpOnAndAQuestionInItsPlaceIsTheModels() {
        val sw = UiNode("e2", "sw", "Wi-Fi", "", "", 800, 200, 950, 260, "ck")
        val s = screen(list, sw)
        val stuck = step("Turn on Wi-Fi")
        assertEquals("e2", tapped(stuck.next(s)))
        val gave = stuck.next(s.copy(seq = 2)) as NamedStep.Decision.GiveUp
        assertTrue(gave.why, gave.why.contains("still off"))
        // A dialog came up instead of the switch changing.
        val asked = step("Turn on Wi-Fi")
        asked.next(s)
        assertEquals(NamedStep.Decision.Pass, asked.next(screen(row("e9", "Turn on Wi-Fi scanning?", 300, "", "txt"), row("e10", "OK", 500), seq = 2)))
    }

    @Test
    fun aNamedRowWithAnUnnamedSwitchOnItsLine() {
        val s = screen(list, row("e2", "Use location", 200), UiNode("e3", "sw", "", "", "", 850, 210, 950, 270, "ckK"), row("e4", "Other", 300))
        assertEquals("e3", tapped(step("Turn off Use location").next(s)))
        assertEquals(NamedStep.Decision.Done, step("Turn on Use location").next(s))
        // A row with no switch at all: the model decides what turning it on means.
        assertEquals(NamedStep.Decision.Pass, step("Turn on Other").next(s))
    }

    @Test
    fun aListIsScrolledToBothEndsBeforeGivingUp() {
        val s = screen(list, row("e2", "Alpha", 200), row("e3", "Beta", 300))
        val moved = screen(list, row("e3", "Beta", 200), row("e4", "Gamma", 300), seq = 2)
        val missing = step("Open Omega")
        assertEquals("down", scrolled(missing.next(s)))
        assertEquals("down", scrolled(missing.next(moved)))
        // The last scroll moved nothing: the bottom. Now up, until that moves nothing either.
        assertEquals("up", scrolled(missing.next(moved.copy(seq = 3))))
        assertEquals("up", scrolled(missing.next(s.copy(seq = 4))))
        val gave = missing.next(s.copy(seq = 5)) as NamedStep.Decision.NotHere
        assertTrue(gave.why, gave.why.contains("“Omega”") && gave.why.contains("both ends"))
        // Every screen it looked at is remembered, so that it is not asked there again.
        assertEquals(setOf(NamedStep.fingerprint(s), NamedStep.fingerprint(moved)), missing.visited)
    }

    @Test
    fun scrollToAndFindEndWhenTheWordsAreThere() {
        val s = screen(list, row("e2", "Alpha", 200))
        val find = step("Scroll down to About phone")
        assertEquals("down", scrolled(find.next(s)))
        assertEquals(NamedStep.Decision.Done, find.next(screen(list, row("e5", "About phone; Pixel", 400), seq = 2)))
        // Plain text is enough to have found it.
        assertEquals(NamedStep.Decision.Done, step("Find Alpha").next(screen(list, row("e2", "Alpha", 200, "", "txt"))))
    }

    @Test
    fun whatTheNameDoesNotSettleIsLeftToTheModel() {
        // Two things with the same name.
        assertEquals(NamedStep.Decision.Pass, step("Tap OK").next(screen(row("e1", "OK", 200), row("e2", "OK", 400))))
        // The name is only the beginning of a longer one, or only a heading: on the real Display page, "Display".
        assertEquals(NamedStep.Decision.Pass, step("Open Display").next(real("settings-display")))
        // Nothing with the name and nothing to scroll: maybe the wrong page, which the model knows about.
        assertEquals(NamedStep.Decision.Pass, step("Open Display").next(screen(row("e1", "Battery", 200))))
        // A tap that changed nothing.
        val s = screen(row("e1", "Share", 200))
        val tap = step("Tap Share")
        assertEquals("e1", tapped(tap.next(s)))
        assertEquals(NamedStep.Decision.Pass, tap.next(s.copy(seq = 2)))
    }

    @Test
    fun aGreyedOutThingIsNotTapped() {
        val gave = step("Open Backup").next(screen(row("e1", "Backup", 200, "cx"))) as NamedStep.Decision.GiveUp
        assertTrue(gave.why, gave.why.contains("greyed out"))
    }

    @Test
    fun theKeyboardAndPasswordFieldsHaveNoName() {
        val s = screen(UiNode("e1", "ime", "keyboard", "", "", 0, 600, 1000, 1000, ""), UiNode("e2", "edit", "Password", "", "", 0, 200, 1000, 280, "cep"))
        assertEquals(NamedStep.Decision.Pass, step("Tap Password").next(s))
        assertEquals(NamedStep.Decision.Pass, step("Tap keyboard").next(s))
        assertNotNull(NamedStep.parse("Tap Password"))
    }

    @Test
    fun thePrintTellsScreensApart() {
        val a = screen(row("e1", "Alpha", 200))
        assertEquals(NamedStep.fingerprint(a), NamedStep.fingerprint(a.copy(seq = 9)))
        assertTrue(NamedStep.fingerprint(a) != NamedStep.fingerprint(screen(row("e1", "Alpha", 300))))
        assertTrue(NamedStep.fingerprint(a) != NamedStep.fingerprint(screen(row("e1", "Alpha", 200, "cK"))))
    }

    @Test
    fun whereScrollingWouldDoSomethingElseNothingIsScrolled() {
        // The home screen: a name there is an app's, which the model opens by name.
        assertEquals(NamedStep.Decision.Pass, step("Open Settings").next(real("launcher")))
        // The quick settings: a swipe there closes the panel.
        assertEquals(NamedStep.Decision.Pass, step("Turn on Bluetooth").next(real("quick-settings")))
        // A pager, and a strip too low to be the page's list.
        val pager = UiNode("e1", "list", "", "", "view_pager", 0, 100, 1000, 900, "s")
        val strip = UiNode("e1", "list", "", "", "chips", 0, 100, 1000, 200, "s")
        assertEquals(NamedStep.Decision.Pass, step("Open Omega").next(screen(pager, row("e2", "Alpha", 200))))
        assertEquals(NamedStep.Decision.Pass, step("Open Omega").next(screen(strip, row("e2", "Alpha", 300))))
        // A wrong page with a list is looked through, then given up on: the Battery page has no Display.
        assertEquals("down", scrolled(step("Open Display").next(real("settings-battery"))))
    }

    @Test
    fun scrollingThatLandsInAnotherAppStops() {
        val s = screen(list, row("e2", "Alpha", 200))
        val seek = step("Open Omega")
        assertEquals("down", scrolled(seek.next(s)))
        val other = ScreenState(2, "com.other", ".Main", false, 0, true, false, false, 0L, 1L, listOf(list, row("e2", "Beta", 200)))
        assertEquals(NamedStep.Decision.Pass, seek.next(other))
    }
}
