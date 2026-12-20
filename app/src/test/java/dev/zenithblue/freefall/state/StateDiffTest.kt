package dev.zenithblue.freefall.state

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StateDiffTest {
    private fun node(id: String, text: String, flags: String = "c", y: Int = 0) =
        UiNode(id = id, role = "btn", text = text, x1 = 0, y1 = y, x2 = 1000, y2 = y + 50, flags = flags)

    private fun state(seq: Long, nodes: List<UiNode>, act: String = ".Main", stable: Boolean = true) = ScreenState(
        seq = seq, pkg = "com.x", act = act, ime = false, rot = 0, stable = stable, loading = false,
        trunc = false, tEventNs = 1, tReadyNs = 2, nodes = nodes,
    )

    private val base = (1..10).map { node("e$it", "item $it", y = it * 60) }

    @Test
    fun detectsAddRemoveAndChange() {
        val cur = base.toMutableList()
        cur.removeAt(2) // e3 removed
        cur[0] = cur[0].copy(flags = "cK") // e1 changed
        cur.add(node("e11", "new", y = 900)) // e11 added
        val d = StateDiff.compute(state(1, base), state(2, cur))
        assertEquals(listOf("e11"), d.add.map { it.id })
        assertEquals(listOf("e3"), d.rm)
        assertEquals(listOf("e1"), d.chg.map { it.second.id })
        assertEquals(3, d.touched)
        assertFalse(d.tooLarge)
        assertTrue(StateDiff.compute(state(1, base), state(2, base)).isEmpty)
    }

    @Test
    fun boundsAndTextChangesCount() {
        val moved = base.map { if (it.id == "e4") it.copy(y1 = it.y1 + 5, y2 = it.y2 + 5) else it }
        assertEquals(listOf("e4"), StateDiff.compute(state(1, base), state(2, moved)).chg.map { it.second.id })
        val renamed = base.map { if (it.id == "e5") it.copy(text = "renamed") else it }
        assertEquals(listOf("e5"), StateDiff.compute(state(1, base), state(2, renamed)).chg.map { it.second.id })
    }

    @Test
    fun moreThanHalfChangedIsTooLarge() {
        val cur = base.mapIndexed { i, n -> if (i < 6) n.copy(text = "changed $i") else n }
        assertTrue(StateDiff.compute(state(1, base), state(2, cur)).tooLarge)
        val half = base.mapIndexed { i, n -> if (i < 5) n.copy(text = "changed $i") else n }
        assertFalse(StateDiff.compute(state(1, base), state(2, half)).tooLarge)
    }

    private fun built(s: ScreenState) = BuiltState(s, s.nodes.associate { it.id to RawNode(text = it.text) }, emptyList(), 1080, 2400)

    private fun type(json: String) = (Json.parseToJsonElement(json) as JsonObject)["type"]!!.jsonPrimitive.content

    @Test
    fun hubSendsFullThenDiffThenFullWhenTooLargeOrActivityChanges() {
        val sent = ArrayList<String>()
        val hub = StateHub { sent.add(it) }
        assertEquals(1L, hub.nextSeq())
        assertEquals(StateHub.Sent.FULL, hub.publish(built(state(hub.nextSeq(), base))))

        val small = base.map { if (it.id == "e2") it.copy(flags = "cK") else it }
        assertEquals(StateHub.Sent.DIFF, hub.publish(built(state(hub.nextSeq(), small))))
        val diff = Json.parseToJsonElement(sent[1]).jsonObject
        assertEquals("diff", diff["type"]!!.jsonPrimitive.content)
        assertEquals(1L, diff["base"]!!.jsonPrimitive.long)
        assertEquals(2L, diff["seq"]!!.jsonPrimitive.long)
        val chg = diff["chg"]!!.jsonArray.single().jsonObject
        assertEquals(setOf("id", "f"), chg.keys) // only the changed field travels
        assertNull(diff["add"])

        val big = small.mapIndexed { i, n -> if (i < 7) n.copy(text = "other $i") else n }
        assertEquals(StateHub.Sent.FULL, hub.publish(built(state(hub.nextSeq(), big))))
        assertEquals(StateHub.Sent.FULL, hub.publish(built(state(hub.nextSeq(), big, act = ".Other"))))
        assertEquals(listOf("state", "diff", "state", "state"), sent.map { type(it) })
    }

    @Test
    fun hubSendsNothingForAnIdenticalRebuildAndKeepsTheSeq() {
        val sent = ArrayList<String>()
        val hub = StateHub { sent.add(it) }
        hub.publish(built(state(hub.nextSeq(), base)))
        assertEquals(StateHub.Sent.NONE, hub.publish(built(state(hub.nextSeq(), base))))
        assertEquals(1, sent.size)
        assertEquals(1L, hub.latestSeq)
        // A flag flip (stable) with no node change still goes out, as an empty diff.
        assertEquals(StateHub.Sent.DIFF, hub.publish(built(state(hub.nextSeq(), base, stable = false))))
        assertEquals(2L, hub.latestSeq)
        // get_state / a new connection forces the next one to be full.
        hub.requestFull()
        assertEquals(StateHub.Sent.FULL, hub.publish(built(state(hub.nextSeq(), base, stable = false))))
    }

    @Test
    fun idsResolveInTheLatestAndPreviousStateOnly() {
        val hub = StateHub { }
        hub.publish(built(state(hub.nextSeq(), listOf(node("e1", "a"), node("e2", "b")))))
        hub.publish(built(state(hub.nextSeq(), listOf(node("e2", "b"), node("e3", "c")))))
        hub.publish(built(state(hub.nextSeq(), listOf(node("e3", "c"), node("e4", "d")))))
        assertTrue(hub.resolve("e4", null) is StateHub.Resolution.Found) // latest
        assertTrue(hub.resolve("e2", null) is StateHub.Resolution.Found) // previous
        assertTrue(hub.resolve("e1", null) is StateHub.Resolution.Stale) // two states ago
        assertTrue(hub.resolve("e9", 3) is StateHub.Resolution.Stale)
        // With the previous seq as a hint, the previous state's node wins for an id in both.
        val viaPrev = hub.resolve("e3", 2) as StateHub.Resolution.Found
        assertEquals(2L, viaPrev.state.state.seq)
        val viaLatest = hub.resolve("e3", 3) as StateHub.Resolution.Found
        assertEquals(3L, viaLatest.state.state.seq)
    }
}
