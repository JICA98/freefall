package dev.zenithblue.freefall.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.exec.ModelDownload
import dev.zenithblue.freefall.overlay.Palette
import dev.zenithblue.freefall.task.TaskLog
import dev.zenithblue.freefall.ui.Ui.show

/**
 * The screen behind the launcher icon (docs/08 §7 and §8): one big Start button, what is
 * connected, and the last tasks. Settings and the Developer screen are one tap away.
 */
class HomeActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var palette: Palette
    private lateinit var start: TextView
    private lateinit var status: TextView
    private lateinit var service: TextView
    private lateinit var controller: TextView
    private lateinit var executor: TextView
    private lateinit var tasks: TextView
    private lateinit var close: Button
    private lateinit var developer: Button
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        palette = Palette(this, settings.accent, 100)
        val page = Ui.page(this)
        Ui.headline(page, "Freefall")
        status = Ui.body(page, "")
        start = Ui.primaryButton(page, "Start Freefall", palette.accent, palette.onAccent) { onStartPressed() }
        close = Ui.button(page, "Close Freefall") {
            Harness.instance?.closeSession("app")
            render()
        }

        Ui.section(page, "Connections")
        val card = Ui.card(page, top = 8)
        service = Ui.body(card, "", top = 0)
        controller = Ui.body(card, "")
        executor = Ui.body(card, "")

        Ui.section(page, "Last tasks")
        tasks = Ui.body(Ui.card(page, top = 8), "", top = 0)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        page.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(this@HomeActivity, 20) })
        Ui.button(row, "Settings", top = 0) { startActivity(Intent(this, SettingsActivity::class.java)) }
        developer = Ui.button(row, "Developer", top = 0) { startActivity(Intent(this, DeveloperActivity::class.java)) }
        Ui.button(row, "Setup", top = 0) { startActivity(Intent(this, OnboardingActivity::class.java)) }

        // First run: the setup cards come before anything else.
        if (savedInstanceState == null && !settings.onboarded) startActivity(Intent(this, OnboardingActivity::class.java))
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun onStartPressed() {
        val h = Harness.instance
        if (h == null) {
            // Nothing can start until the accessibility service is on; the setup cards say how.
            startActivity(Intent(this, OnboardingActivity::class.java).putExtra(OnboardingActivity.EXTRA_CARD, 1))
            return
        }
        if (h.sessionOpen && h.arbiter.state == AgentState.RUNNING) {
            h.stopTask("app")
        } else {
            h.openSession()
            h.overlay.expand()
        }
        render()
    }

    private fun render() {
        val h = Harness.instance
        developer.visibility = if (settings.developer) android.view.View.VISIBLE else android.view.View.GONE
        if (h == null) {
            status.show("Freefall is off. It needs its accessibility service to see the screen and act on it.")
            start.show("Set up Freefall")
            close.visibility = android.view.View.GONE
            service.show("Accessibility service: off")
            controller.show("Controller: service is off")
            executor.show(executorLine())
            tasks.show(taskLines(TaskLog().also { it.load(settings.taskLog) }))
            return
        }
        val running = h.sessionOpen && h.arbiter.state == AgentState.RUNNING
        status.show(
            when {
                !h.sessionOpen -> "Closed. Start Freefall to bring back the bar."
                h.arbiter.state == AgentState.RUNNING -> "Ready. The bar is at the edge of your screen; tap it to ask for something."
                h.arbiter.state == AgentState.PAUSED_BY_USER -> "Paused: you are in control. Resume from the bar, or start again here."
                else -> "Stopped. Start Freefall to let it act again."
            }
        )
        start.show(if (running) "Stop" else "Start Freefall")
        close.visibility = if (h.sessionOpen) android.view.View.VISIBLE else android.view.View.GONE
        service.show("Accessibility service: on")
        controller.show("Controller: ${if (h.sessionOpen) h.controller.status else "session is closed"}")
        executor.show(executorLine())
        h.taskLog.closeIfIdle(System.currentTimeMillis())
        tasks.show(taskLines(h.taskLog))
    }

    private fun executorLine(): String {
        val line = "Executor: " + (Harness.instance?.executor?.line() ?: "starts with the accessibility service")
        // A download started in the setup cards goes on here; say how far it is.
        val d = ModelDownloads.get(this).state
        return if (d.phase == ModelDownload.Phase.RUNNING) "$line\nModel download: ${ModelDownload.progressText(d.done, d.total)}" else line
    }

    private fun taskLines(log: TaskLog): String {
        val list = log.tasks()
        if (list.isEmpty()) return "Nothing yet. Tasks you give Freefall show up here with how long they took."
        return list.joinToString("\n") { t ->
            val secs = (t.durationMs + 500) / 1000
            val took = if (secs >= 60) "${secs / 60} min ${secs % 60} s" else "$secs s"
            val steps = if (t.steps == 1) "1 step" else "${t.steps} steps"
            "${t.title.ifEmpty { "Task from the controller" }}\n    $took · $steps · ${t.end}"
        }
    }
}
