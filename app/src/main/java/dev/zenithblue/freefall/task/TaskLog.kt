package dev.zenithblue.freefall.task

/**
 * The last few tasks for the home screen (docs/08 §8): what was asked, how long it took and
 * how many steps it was. The app does not know what a planner calls a task, so a task is
 * what happens between a request and its end:
 *  - it starts when the user sends text from the bar, or with the first action after an idle gap;
 *  - every action that ran counts as one step;
 *  - it ends with a `done` or `escalate` action, with Stop, or after [IDLE_MS] without an action.
 * Pure Kotlin with times passed in; persisted as one line per task.
 */
class TaskLog(private val max: Int = MAX_TASKS) {
    data class Task(val title: String, val startMs: Long, val endMs: Long, val steps: Int, val end: String) {
        val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0)
    }

    private val done = ArrayList<Task>()
    private var title = ""
    private var startMs = 0L
    private var lastMs = 0L
    private var steps = 0
    private var open = false

    /** Finished tasks, newest first. */
    @Synchronized
    fun tasks(): List<Task> = done.toList()

    /** A task that is running now, or null. */
    @Synchronized
    fun current(nowMs: Long): Task? = if (open) Task(title, startMs, nowMs, steps, "") else null

    @Synchronized
    fun onUserText(text: String, nowMs: Long) {
        closeIfIdle(nowMs)
        if (open && steps > 0) finish(lastMs, END_NEW_REQUEST)
        title = text.trim().replace('\n', ' ').take(MAX_TITLE)
        startMs = nowMs
        lastMs = nowMs
        steps = 0
        open = true
    }

    /** One action ran. [kind] is the action's name; `done` and `escalate` end the task. */
    @Synchronized
    fun onAction(kind: String, nowMs: Long) {
        closeIfIdle(nowMs)
        if (!open) {
            title = ""
            startMs = nowMs
            steps = 0
            open = true
        }
        lastMs = nowMs
        when (kind) {
            "done" -> finish(nowMs, END_DONE)
            "escalate" -> finish(nowMs, END_ESCALATED)
            else -> steps++
        }
    }

    @Synchronized
    fun onStop(nowMs: Long) {
        if (open) finish(nowMs, END_STOPPED)
    }

    /** Ends a task nobody ended; call it before reading. */
    @Synchronized
    fun closeIfIdle(nowMs: Long) {
        if (open && nowMs - lastMs > IDLE_MS) finish(lastMs, END_IDLE)
    }

    private fun finish(endMs: Long, end: String) {
        open = false
        if (steps == 0 && title.isEmpty()) return
        done.add(0, Task(title, startMs, endMs, steps, end))
        while (done.size > max) done.removeAt(done.size - 1)
    }

    /** One task per line: start, end, steps, how it ended, title. */
    @Synchronized
    fun save(): String = done.joinToString("\n") { "${it.startMs}\t${it.endMs}\t${it.steps}\t${it.end}\t${it.title.replace('\t', ' ')}" }

    @Synchronized
    fun load(text: String) {
        done.clear()
        for (line in text.lines()) {
            val p = line.split('\t', limit = 5)
            if (p.size != 5) continue
            val start = p[0].toLongOrNull() ?: continue
            val end = p[1].toLongOrNull() ?: continue
            val n = p[2].toIntOrNull() ?: continue
            done.add(Task(p[4], start, end, n, p[3]))
            if (done.size >= max) break
        }
    }

    companion object {
        const val MAX_TASKS = 5
        const val MAX_TITLE = 80
        const val IDLE_MS = 60_000L
        const val END_DONE = "done"
        const val END_ESCALATED = "escalated"
        const val END_STOPPED = "stopped"
        const val END_IDLE = "idle"
        const val END_NEW_REQUEST = "new request"
    }
}
