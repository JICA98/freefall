package dev.zenithblue.freefall.bench

import android.content.Context
import dev.zenithblue.freefall.net.Inbound
import java.io.File

/** Appends benchmark rows to logs/bench.csv in app-private storage. */
class LatencyLog(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "logs")
    val file = File(dir, "bench.csv")

    @Synchronized
    fun append(row: BenchRow) = write(benchLine(row))

    /** One step of the on-device executor (docs/09 §3), in the same file as the benchmark rows. */
    @Synchronized
    fun appendStep(m: Inbound.ExecStep) = write(stepLine(m))

    private fun write(line: String) {
        try {
            if (!dir.exists()) dir.mkdirs()
            // A file from before the step columns existed is kept under another name.
            if (file.exists() && file.length() > 0L && file.useLines { it.firstOrNull() } != HEADER) {
                file.renameTo(File(dir, "bench-old-${System.currentTimeMillis()}.csv"))
            }
            if (!file.exists() || file.length() == 0L) file.writeText(HEADER + "\n")
            file.appendText(line + "\n")
        } catch (e: Exception) {
            // Logging must never break a run.
        }
    }

    /** Writes [content] next to the bench log and returns the file (used for timeline export). */
    @Synchronized
    fun writeSibling(name: String, content: String): File? = try {
        if (!dir.exists()) dir.mkdirs()
        File(dir, name).also { it.writeText(content) }
    } catch (e: Exception) {
        null
    }

    companion object {
        const val STEP_COLUMNS = "prompt_tokens,cached_tokens,generated_tokens,prefill_ms,generate_ms,total_ms"

        /** The benchmark's columns as before, then the executor's; each kind of row leaves the other's empty. */
        const val HEADER = BenchRow.CSV_HEADER + "," + STEP_COLUMNS

        fun benchLine(row: BenchRow): String = row.toCsv() + ",,,,,,"

        /**
         * run_id `exec:<subgoal id>`, variant `executor`, mode `ondevice` (the model decided) or
         * `rule` (a named step, without the model), trial = the step.
         * t_ready = the state was ready, t_recv = the model had decided, t_exec_end = the
         * dispatcher started on the action. total_ms = t_exec_end − t_ready.
         */
        fun stepLine(m: Inbound.ExecStep): String {
            val sg = m.sg.replace(',', '_').replace('\n', ' ')
            return "exec:$sg,executor,${if (m.by == "rule") "rule" else "ondevice"},${m.step},,,,${m.tReadyNs},${m.tDecidedNs},${m.tDispatchNs},,${if (m.ok) 1 else 0}," +
                "${m.promptTokens},${m.cachedTokens},${m.generatedTokens},${m.prefillMs},${m.generateMs},${m.totalMs}"
        }
    }

    @Synchronized
    fun clear() {
        try {
            file.delete()
        } catch (e: Exception) {
            // ignore
        }
    }
}
