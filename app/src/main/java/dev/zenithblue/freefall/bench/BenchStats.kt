package dev.zenithblue.freefall.bench

/** One benchmark trial, all times in device elapsedRealtimeNanos (docs/05-benchmark.md). */
data class BenchRow(
    val runId: String,
    val variant: String,
    val mode: String,
    val trial: Int,
    val debounceMs: Long,
    val tVisible: Long,
    val tEvent: Long,
    val tReady: Long,
    val tRecv: Long,
    val tExecEnd: Long,
    val tClicked: Long,
    val ok: Boolean,
) {
    fun toCsv(): String =
        "$runId,$variant,$mode,$trial,$debounceMs,$tVisible,$tEvent,$tReady,$tRecv,$tExecEnd,$tClicked,${if (ok) 1 else 0}"

    companion object {
        const val CSV_HEADER =
            "run_id,variant,mode,trial,debounce_ms,t_visible,t_event,t_ready,t_recv,t_exec_end,t_clicked,ok"
    }
}

/** Median and p90 of one derived column, in milliseconds. */
data class Stat(val name: String, val medianMs: Double, val p90Ms: Double)

object BenchStats {
    /** Trials used for the statistics: successful ones, without the first (warm-up) trial. */
    fun usable(rows: List<BenchRow>): List<BenchRow> {
        if (rows.isEmpty()) return rows
        val first = rows.minOf { it.trial }
        return rows.filter { it.ok && it.trial != first }
    }

    /**
     * event_lag = t_event − t_visible, build = t_ready − t_event, decide = t_recv − t_ready,
     * act = t_clicked − t_recv, total = t_clicked − t_visible.
     */
    fun derive(rows: List<BenchRow>): List<Stat> {
        val used = usable(rows)
        if (used.isEmpty()) return emptyList()
        return listOf(
            stat("event_lag", used.map { it.tEvent - it.tVisible }),
            stat("build", used.map { it.tReady - it.tEvent }),
            stat("decide", used.map { it.tRecv - it.tReady }),
            stat("act", used.map { it.tClicked - it.tRecv }),
            stat("total", used.map { it.tClicked - it.tVisible }),
        )
    }

    private fun stat(name: String, ns: List<Long>): Stat =
        Stat(name, percentile(ns, 50.0) / 1e6, percentile(ns, 90.0) / 1e6)

    /** Linear interpolation between closest ranks. */
    fun percentile(values: List<Long>, p: Double): Double {
        require(values.isNotEmpty()) { "no values" }
        val sorted = values.sorted()
        if (sorted.size == 1) return sorted[0].toDouble()
        val rank = p / 100.0 * (sorted.size - 1)
        val lo = rank.toInt().coerceIn(0, sorted.size - 1)
        val hi = (lo + 1).coerceAtMost(sorted.size - 1)
        val frac = rank - lo
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
    }

    fun format(stats: List<Stat>, usedTrials: Int, totalTrials: Int): String {
        if (stats.isEmpty()) return "No successful trials ($totalTrials run)."
        val sb = StringBuilder()
        sb.append("Trials used: ").append(usedTrials).append(" of ").append(totalTrials)
            .append(" (first trial discarded as warm-up)\n")
        sb.append(String.format(java.util.Locale.US, "%-10s %10s %10s\n", "stage", "median ms", "p90 ms"))
        for (s in stats) {
            sb.append(String.format(java.util.Locale.US, "%-10s %10.1f %10.1f\n", s.name, s.medianMs, s.p90Ms))
        }
        return sb.toString()
    }
}
