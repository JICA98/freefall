package dev.zenithblue.freefall.bench

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.Target
import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchStatsTest {
    private fun row(trial: Int, totalMs: Long, ok: Boolean = true): BenchRow {
        val v = 1_000_000_000L * trial
        val ms = 1_000_000L
        return BenchRow("r1", "native", "local", trial, 100, v, v + 10 * ms, v + 120 * ms, v + 121 * ms, v + totalMs * ms - ms, v + totalMs * ms, ok)
    }

    @Test
    fun percentilesInterpolate() {
        assertEquals(3.0, BenchStats.percentile(listOf(1, 2, 3, 4, 5), 50.0), 1e-9)
        assertEquals(4.6, BenchStats.percentile(listOf(1, 2, 3, 4, 5), 90.0), 1e-9)
        assertEquals(7.0, BenchStats.percentile(listOf(7), 90.0), 1e-9)
        assertEquals(2.5, BenchStats.percentile(listOf(4, 1, 3, 2), 50.0), 1e-9)
    }

    @Test
    fun firstTrialAndFailuresAreLeftOut() {
        val rows = listOf(row(1, 900), row(2, 200), row(3, 210), row(4, 5000, ok = false), row(5, 220))
        assertEquals(listOf(2, 3, 5), BenchStats.usable(rows).map { it.trial })
        val stats = BenchStats.derive(rows).associateBy { it.name }
        assertEquals(setOf("event_lag", "build", "decide", "act", "total"), stats.keys)
        assertEquals(210.0, stats.getValue("total").medianMs, 1e-6)
        assertEquals(10.0, stats.getValue("event_lag").medianMs, 1e-6)
        assertEquals(110.0, stats.getValue("build").medianMs, 1e-6)
        assertEquals(1.0, stats.getValue("decide").medianMs, 1e-6)
        assertTrue(BenchStats.derive(emptyList()).isEmpty())
        assertTrue(BenchStats.format(BenchStats.derive(rows), 3, 5).contains("total"))
    }

    @Test
    fun csvRowMatchesTheHeader() {
        val header = BenchRow.CSV_HEADER.split(',')
        val cells = row(2, 200).toCsv().split(',')
        assertEquals(12, header.size)
        assertEquals(header.size, cells.size)
        assertEquals("r1", cells[0])
        assertEquals("1", cells[11])
    }

    @Test
    fun dummyExecutorTapsTheTarget() {
        fun state(vararg texts: String) = ScreenState(
            1, "dev.zenithblue.freefall", ".ui.BenchActivity", false, 0, true, false, false, 0, 0,
            texts.mapIndexed { i, t -> UiNode("e${i + 1}", "btn", t, x1 = 0, y1 = 0, x2 = 10, y2 = 10) },
        )
        assertEquals(Action.Tap(Target.Id("e2")), DummyExecutor.decide(state("Waiting…", "TARGET")))
        assertNull(DummyExecutor.decide(state("Waiting…", "Send")))
    }
}
