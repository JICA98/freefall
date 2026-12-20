package dev.zenithblue.freefall.bench

import android.content.Context
import java.io.File

/** Appends benchmark rows to logs/bench.csv in app-private storage. */
class LatencyLog(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "logs")
    val file = File(dir, "bench.csv")

    @Synchronized
    fun append(row: BenchRow) {
        try {
            if (!dir.exists()) dir.mkdirs()
            if (!file.exists() || file.length() == 0L) file.writeText(BenchRow.CSV_HEADER + "\n")
            file.appendText(row.toCsv() + "\n")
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

    @Synchronized
    fun clear() {
        try {
            file.delete()
        } catch (e: Exception) {
            // ignore
        }
    }
}
