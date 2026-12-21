package dev.zenithblue.freefall.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.ui.Ui.show
import dev.zenithblue.freefall.net.Protocol
import dev.zenithblue.freefall.overlay.Palette

/**
 * The user's settings (docs/08 §8.3). Also what a long press on the Quick Settings tile
 * opens. Every change is saved at once and reaches the running service at once.
 */
class SettingsActivity : Activity() {
    private lateinit var executorLine: android.widget.TextView
    private lateinit var settings: Settings
    private lateinit var developerButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        title = "Settings"
        settings = Settings(this)
        val page = Ui.page(this)

        Ui.section(page, "Custom instructions").apply { (layoutParams as LinearLayout.LayoutParams).topMargin = 0 }
        Ui.caption(page, "Anything Freefall should always keep in mind. Sent to the planner when the app connects.")
        val instructions = EditText(this).apply {
            setText(settings.customInstructions)
            hint = "For example: always use dark theme; my work email is the second account"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
            maxLines = 6
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        page.addView(instructions)
        Ui.button(page, "Save instructions", top = 2) {
            settings.customInstructions = instructions.text.toString()
            apply()
            toast("Saved")
        }

        Ui.section(page, "Action speed")
        Ui.caption(page, "How the finger moves. Only Deliberate makes the agent wait for it.")
        Ui.choice(page, listOf("deliberate" to "Deliberate", "balanced" to "Balanced", "fast" to "Fast"), settings.actionSpeed) {
            settings.actionSpeed = it
            apply()
        }

        Ui.section(page, "Executor")
        Ui.caption(page, "Where the model that picks each step runs. On-device needs the model file on this phone; Auto uses it when it is there, and a controller otherwise.")
        Ui.choice(page, listOf("device" to "On-device", "cloud" to "Cloud", "auto" to "Auto"), settings.executor) {
            settings.executor = it
            apply()
            executorLine.show(executorText())
        }
        executorLine = Ui.caption(page, executorText())
        Ui.button(page, "On-device model", top = 2) { startActivity(Intent(this, ModelActivity::class.java)) }

        Ui.section(page, "Reply style")
        val sizeLabel = Ui.body(page, "")
        fun showSize(v: Int) {
            sizeLabel.text = "Text size: $v"
        }
        showSize(settings.replyTextSp)
        Ui.slider(page, 12, 20, settings.replyTextSp, ::showSize) {
            settings.replyTextSp = it
            apply()
        }
        val opacityLabel = Ui.body(page, "")
        fun showOpacity(v: Int) {
            opacityLabel.text = "Background opacity: $v %"
        }
        showOpacity(settings.barOpacity)
        Ui.slider(page, 60, 100, settings.barOpacity, ::showOpacity) {
            settings.barOpacity = it
            apply()
        }
        Ui.body(page, "Accent colour")
        val accents = listOf("system" to "System") + Palette.ACCENTS.keys.map { it to it.replaceFirstChar { c -> c.uppercase() } }
        Ui.choice(page, accents.take(3), settings.accent) { pickAccent(it) }.also { accentTop = it }
        Ui.choice(page, accents.drop(3), settings.accent) { pickAccent(it) }.also { accentBottom = it }

        Ui.section(page, "Control")
        Ui.switchRow(page, "Resume by itself after I stop touching, with a countdown I can cancel", settings.autoResume) {
            settings.autoResume = it
            apply()
        }
        Ui.body(page, "Keep the bar expanded while working", top = 14)
        Ui.choice(page, listOf("auto" to "Automatic", "always" to "Always", "never" to "Never"), settings.keepExpanded) {
            settings.keepExpanded = it
            apply()
        }

        Ui.section(page, "Memory")
        Ui.caption(page, "Asks the planner to forget what it has learned about you.")
        Ui.button(page, "Reset memory") {
            val h = Harness.instance
            if (h == null || !h.sessionOpen) {
                toast("Freefall is not running, so there is nobody to tell")
            } else {
                h.router.broadcast(Protocol.resetMemory())
                h.timeline.add("bar", "reset_memory sent")
                toast("Sent")
            }
        }

        Ui.section(page, "Blocked apps")
        Ui.caption(page, "Freefall never acts in these apps. Package names, separated by commas.")
        val deny = EditText(this).apply {
            setText(settings.denylist.sorted().joinToString(", "))
            hint = "com.example.bank, com.example.wallet"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        page.addView(deny)
        Ui.button(page, "Save blocked apps", top = 2) {
            settings.denylist = Settings.parseDenylist(deny.text.toString())
            apply()
            toast("Saved")
        }

        Ui.section(page, "Developer")
        Ui.switchRow(page, "Show developer options", settings.developer) {
            settings.developer = it
            developerButton.visibility = if (it) View.VISIBLE else View.GONE
        }
        developerButton = Ui.button(page, "Open developer options") { startActivity(Intent(this, DeveloperActivity::class.java)) }
        developerButton.visibility = if (settings.developer) View.VISIBLE else View.GONE
    }

    private var accentTop: android.widget.RadioGroup? = null
    private var accentBottom: android.widget.RadioGroup? = null
    private var picking = false

    /** The accents are two rows of radio buttons that act as one group. */
    private fun pickAccent(name: String) {
        if (picking) return
        picking = true
        val inTop = name == "system" || Palette.ACCENTS.keys.take(2).contains(name)
        (if (inTop) accentBottom else accentTop)?.clearCheck()
        picking = false
        settings.accent = name
        apply()
    }

    private fun apply() {
        Harness.instance?.applySettings()
    }

    override fun onResume() {
        super.onResume()
        executorLine.show(executorText())
    }

    /** Model name and the last step's time, when there is one (docs/09 §3). */
    private fun executorText(): String = Harness.instance?.executor?.line() ?: "Freefall is not running."

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }
}
