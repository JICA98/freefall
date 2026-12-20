package dev.zenithblue.freefall.log

/** A small ring of timestamped steps, for the main screen and for debugging. Thread safe. */
class Timeline(private val capacity: Int = 200, private val nowNs: () -> Long) {

    data class Entry(val tNs: Long, val tag: String, val message: String)

    private val entries = ArrayDeque<Entry>(capacity)

    @Volatile
    var onChange: (() -> Unit)? = null

    /** Gets every entry as it is added (debug builds mirror the timeline to logcat). */
    @Volatile
    var sink: ((Entry) -> Unit)? = null

    fun add(tag: String, message: String) {
        add(nowNs(), tag, message)
    }

    fun add(tNs: Long, tag: String, message: String) {
        val entry = Entry(tNs, tag, message)
        synchronized(entries) {
            if (entries.size >= capacity) entries.removeFirst()
            entries.addLast(entry)
        }
        sink?.invoke(entry)
        onChange?.invoke()
    }

    /** The newest [count] entries, newest first. */
    fun last(count: Int): List<Entry> = synchronized(entries) {
        entries.toList().takeLast(count).reversed()
    }

    /** All entries as CSV, oldest first. */
    fun toCsv(): String {
        val sb = StringBuilder("t_ns,tag,message\n")
        val copy = synchronized(entries) { entries.toList() }
        for (e in copy) {
            sb.append(e.tNs).append(',').append(csv(e.tag)).append(',').append(csv(e.message)).append('\n')
        }
        return sb.toString()
    }

    companion object {
        fun csv(s: String): String =
            if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
                "\"" + s.replace("\"", "\"\"").replace('\n', ' ').replace('\r', ' ') + "\""
            } else {
                s
            }
    }
}
