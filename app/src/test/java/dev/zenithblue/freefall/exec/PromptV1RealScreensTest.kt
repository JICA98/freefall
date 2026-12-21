package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.state.RawDump
import dev.zenithblue.freefall.state.ScreenStateBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Where the real cases of `tools/tests/golden_v1` come from.
 *
 * `app/src/test/resources/dumps` holds accessibility trees taken with `dump_raw` on the
 * Android 14 emulator of the CI device job. This test builds the state from each tree with the
 * app's own code, the way the device does, and checks that the ModelView dump it gives is the
 * `.in.json` of the golden case with the same name. So those inputs are real ModelView dumps;
 * `PromptV1GoldenTest` then holds the port to what to_v1.py makes of them.
 *
 * With `FF_WRITE_GOLDEN_INPUTS=1` in the environment the test writes the `.in.json` files
 * instead (then run `tools/executor_v1/make_golden.py`).
 */
class PromptV1RealScreensTest {
    private val golden = sequenceOf(File("../tools/tests/golden_v1"), File("tools/tests/golden_v1")).first { it.isDirectory }
    private val dumps = sequenceOf(File("src/test/resources/dumps"), File("app/src/test/resources/dumps")).first { it.isDirectory }

    private class Task(val subgoal: String, val goal: String, val last: String = "[]")

    /** What the executor was asked on each screen. The screens are real; these lines are made up for the test. */
    private val tasks = mapOf(
        "settings-home" to Task("Open Display", "Turn on dark theme"),
        "settings-home-scrolled" to Task("Open System", "Check for a system update", """[{"scroll":{"dir":"down"}}]"""),
        "settings-display" to Task("Turn on Dark theme", "Turn on dark theme", """[{"open_app":"Settings"},{"tap":"e9"}]"""),
        "settings-network" to Task("Open Internet", "Connect to the Wi-Fi network AndroidWifi", """[{"open_app":"Settings"},{"tap":"e3"}]"""),
        "search-empty" to Task("Type wifi into the search field", "Open the Wi-Fi settings", """[{"open_app":"Settings"},{"tap":"e1"}]"""),
        "search-results" to Task("Open the first result", "Find the blue light setting", """[{"tap":"e1"},{"type":{"id":"e2","text":"blue"}}]"""),
        "settings-search-keyboard" to Task("Open the Wi-Fi result", "Turn on Wi-Fi", """[{"tap":"e1"},{"type":{"id":"e2","text":"wifi"}}]"""),
        "launcher" to Task("Open the Settings app", "Turn on dark theme"),
        "notification-shade" to Task("Clear all notifications", "Clear my notifications", """[{"key":"home"}]"""),
        "quick-settings" to Task("Turn on Bluetooth", "Turn on Bluetooth"),
    )

    private fun task(name: String) = tasks[name] ?: Task("Go back to the home screen", "Open the $name screen and come back")

    /** Golden case name -> the tree it is built from. */
    private fun realCases(): Map<String, File> {
        val out = sortedMapOf<String, File>()
        File(dumps, "tour").listFiles()?.filter { it.name.endsWith(".json") }?.forEach { out[it.name.removeSuffix(".json")] = it }
        out["02-settings-search-keyboard"] = File(dumps, "settings_search_keyboard_emulator_api34.json")
        return out
    }

    private fun dumpOf(case: String, tree: File): String {
        val snap = RawDump.toSnapshot(tree.readText(Charsets.UTF_8))
        val state = ScreenStateBuilder().build(snap, 1, true, 0L) { 1L }.state
        val t = task(case.substringAfter('-'))
        val last: List<JsonElement> = Json.parseToJsonElement(t.last).jsonArray.toList()
        return dump(ModelPrompt.dump(t.subgoal, t.goal, last, ModelView.of(state)))
    }

    /** Compact JSON with nothing outside ASCII escaped, as Python writes it with ensure_ascii=False. */
    private fun dump(e: JsonElement): String = StringBuilder().also { PromptV1.dump(e, it) }.toString()

    @Test
    fun theRealGoldenInputsAreModelViewDumpsOfRealTrees() {
        val cases = realCases()
        assertTrue("no real trees in $dumps", cases.isNotEmpty())
        val write = System.getenv("FF_WRITE_GOLDEN_INPUTS") == "1"
        for ((case, tree) in cases) {
            val file = File(golden, "$case.in.json")
            val made = dumpOf(case, tree)
            if (write) file.writeText(made, Charsets.UTF_8)
            assertTrue("$case: ${file.name} is missing; run this test once with FF_WRITE_GOLDEN_INPUTS=1", file.exists())
            assertEquals(case, file.readText(Charsets.UTF_8), made)
        }
    }

    @Test
    fun realScreensGoThroughTheWholePathAndBack() {
        for ((case, tree) in realCases()) {
            val snap = RawDump.toSnapshot(tree.readText(Charsets.UTF_8))
            val state = ScreenStateBuilder().build(snap, 1, true, 0L) { 1L }.state
            val turn = ModelPrompt.turn("s", "g", emptyList(), state, GoldenTokens.counter())
            val lines = turn.user.split("\n")
            assertEquals(case, turn.n, lines.size - 1)
            assertEquals(case, state.pkg, Json.parseToJsonElement(lines[0]).jsonObject["pkg"]!!.jsonPrimitive.content)
            // Every id the model can name leads back to one element of the state, each to a different one.
            val stable = (1..turn.n).map { turn.view.stableId("e$it")!! }
            assertEquals(case, stable.size, stable.toSet().size)
            assertTrue(case, state.nodes.map { it.id }.containsAll(stable))
            // The keyboard is one line at most, never its keys.
            assertTrue(case, lines.drop(1).count { it.split(" ")[1] == "ime" } <= 1)
        }
    }
}
