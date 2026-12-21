package dev.zenithblue.freefall.task

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskLogTest {
    @Test
    fun aRequestItsStepsAndDoneMakeOneTask() {
        val log = TaskLog()
        log.onUserText("turn on dark theme", 1_000)
        log.onAction("open_app", 2_000)
        log.onAction("tap", 3_000)
        log.onAction("tap", 4_500)
        assertEquals(3, log.current(5_000)!!.steps)
        log.onAction("done", 6_000)
        assertNull(log.current(6_001))
        val t = log.tasks().single()
        assertEquals("turn on dark theme", t.title)
        assertEquals(3, t.steps)
        assertEquals(5_000, t.durationMs)
        assertEquals(TaskLog.END_DONE, t.end)
    }

    @Test
    fun stopIdleAndANewRequestAlsoEndATask() {
        val log = TaskLog()
        log.onAction("tap", 1_000) // started by a controller, no request text
        log.onStop(2_000)
        assertEquals(TaskLog.END_STOPPED, log.tasks()[0].end)
        assertEquals("", log.tasks()[0].title)

        log.onUserText("first", 10_000)
        log.onAction("tap", 11_000)
        log.onUserText("second", 12_000)
        assertEquals(TaskLog.END_NEW_REQUEST, log.tasks()[0].end)
        log.onAction("scroll", 13_000)
        log.closeIfIdle(13_000 + TaskLog.IDLE_MS + 1)
        assertEquals("second", log.tasks()[0].title)
        assertEquals(TaskLog.END_IDLE, log.tasks()[0].end)
        assertEquals(1_000, log.tasks()[0].durationMs)

        log.onAction("escalate", 200_000)
        // An escalate with nothing before it and no request is not a task.
        assertEquals(3, log.tasks().size)
    }

    @Test
    fun keepsTheLastFiveAndSurvivesSaving() {
        val log = TaskLog()
        for (i in 1..7) {
            log.onUserText("task $i\twith a tab", i * 100_000L)
            log.onAction("tap", i * 100_000L + 500)
            log.onAction("done", i * 100_000L + 900)
        }
        assertEquals(5, log.tasks().size)
        assertEquals("task 7\twith a tab", log.tasks()[0].title)
        assertEquals("task 3\twith a tab", log.tasks()[4].title)

        val again = TaskLog()
        again.load(log.save())
        assertEquals(5, again.tasks().size)
        assertEquals("task 7 with a tab", again.tasks()[0].title)
        assertEquals(log.tasks().map { it.steps to it.durationMs }, again.tasks().map { it.steps to it.durationMs })
        again.load("garbage\n1\t2\tx\tdone\ttitle")
        assertTrue(again.tasks().isEmpty())
    }
}
