package dev.zenithblue.freefall.ui

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings as SystemSettings
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.overlay.Palette

/**
 * First-run setup in four cards (docs/08 §8.1): what Freefall does, the accessibility
 * service, the microphone (optional) and notifications. Every card shows whether its
 * permission is granted and checks again whenever the user comes back to the app.
 */
class OnboardingActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var palette: Palette
    private var card = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        title = "Set up Freefall"
        settings = Settings(this)
        palette = Palette(this, settings.accent, 100)
        card = savedInstanceState?.getInt(STATE_CARD) ?: intent.getIntExtra(EXTRA_CARD, 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_CARD, card)
    }

    override fun onResume() {
        super.onResume()
        build()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        build()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun go(to: Int) {
        if (to >= CARDS) {
            settings.onboarded = true
            // The first Start: the bar opens so the user sees where Freefall lives.
            Harness.instance?.let {
                it.openSession()
                it.overlay.expand()
            }
            finish()
            return
        }
        card = to.coerceAtLeast(0)
        build()
    }

    private fun build() {
        val page = Ui.page(this)
        Ui.caption(page, "Step ${card + 1} of $CARDS", top = 0)
        when (card) {
            0 -> {
                Ui.headline(page, "Freefall does things on your phone for you")
                Ui.body(page, "Ask in the bar at the edge of your screen, by typing or by voice. Freefall then taps, types and scrolls in your apps while you watch, or points at what to press when you only want to be shown.", top = 12)
                Ui.body(page, "You always win. Touch the screen and it pauses at once. Before it sends, buys or deletes anything it shows you what it is about to press and waits.", top = 12)
                Ui.body(page, "To stop it for good, press volume down twice.", top = 12)
                next(page, "Get started")
            }
            1 -> {
                val on = Harness.instance != null
                Ui.headline(page, "Turn on the accessibility service")
                Ui.body(page, "This is how Freefall sees what is on the screen and presses things. Nothing leaves the phone except to the controller you set up yourself.", top = 12)
                status(page, on, "The service is on", "The service is off")
                if (!on) {
                    Ui.primaryButton(page, "Open accessibility settings", palette.accent, palette.onAccent) {
                        // A task of its own, so that coming back to Freefall shows Freefall and not the settings page.
                        startActivity(Intent(SystemSettings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    Ui.caption(page, "There, pick “Freefall agent” under downloaded apps and switch it on.", top = 8)
                }
                if (Build.VERSION.SDK_INT >= 33 && !on) {
                    val help = Ui.card(page, top = 20)
                    Ui.body(help, "Is the switch greyed out?", top = 0).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD }
                    Ui.caption(help, "Android blocks this setting for apps that were not installed from a store. Allow it once:")
                    help.addView(RestrictedSteps(this, palette), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 132)).apply { topMargin = Ui.dp(this@OnboardingActivity, 10) })
                    Ui.button(help, "Open App info") {
                        startActivity(Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
                next(page, if (on) "Next" else "Skip for now")
            }
            2 -> {
                val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                Ui.headline(page, "Talk to Freefall (optional)")
                Ui.body(page, "With the microphone you can say what you want instead of typing it. You can skip this and type; you can also change your mind later.", top = 12)
                Ui.caption(page, "Voice input is not finished in this version: the bar shows the listening state, and nothing is recorded yet.", top = 10)
                status(page, granted, "Microphone allowed", "Microphone not allowed")
                if (!granted) {
                    Ui.primaryButton(page, "Allow the microphone", palette.accent, palette.onAccent) {
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                    }
                }
                next(page, if (granted) "Next" else "Skip")
            }
            else -> {
                val granted = notificationsAllowed()
                Ui.headline(page, "Keep Stop within reach")
                Ui.body(page, "While Freefall is open it keeps one notification with what it is doing and the buttons Stop and Close, so you can end a task from anywhere.", top = 12)
                status(page, granted, "Notifications allowed", "Notifications not allowed")
                if (!granted) {
                    Ui.primaryButton(page, "Allow notifications", palette.accent, palette.onAccent) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
                        } else {
                            startActivity(
                                Intent(SystemSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(SystemSettings.EXTRA_APP_PACKAGE, packageName)
                            )
                        }
                    }
                }
                next(page, "Done")
            }
        }
    }

    private fun status(page: LinearLayout, ok: Boolean, yes: String, no: String) {
        val v: TextView = Ui.body(page, if (ok) "✓  $yes" else "○  $no", top = 18)
        v.typeface = android.graphics.Typeface.DEFAULT_BOLD
        v.setTextColor(if (ok) 0xFF2E7D32.toInt() else palette.danger)
        v.contentDescription = if (ok) yes else no
    }

    private fun next(page: LinearLayout, label: String) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        page.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(this@OnboardingActivity, 28) })
        if (card > 0) Ui.button(row, "Back", top = 0) { go(card - 1) }
        val b: Button = Ui.button(row, label, top = 0) { go(card + 1) }
        b.contentDescription = label
    }

    private fun notificationsAllowed(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * The three taps that allow a restricted setting for a sideloaded app, lit up one after
     * the other so the order is clear. Stands still when animations are switched off.
     */
    private class RestrictedSteps(context: Context, private val palette: Palette) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val steps = listOf("1   Open App info for Freefall", "2   Tap ⋮ at the top right", "3   Tap “Allow restricted settings”")
        private val still = try {
            SystemSettings.Global.getFloat(context.contentResolver, SystemSettings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        } catch (e: Exception) {
            false
        }

        init {
            contentDescription = steps.joinToString(". ")
        }

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val rowH = height / steps.size.toFloat()
            val lit = if (still) -1 else ((SystemClock.uptimeMillis() / 1300L) % steps.size).toInt()
            text.textSize = 15f * d
            for ((i, s) in steps.withIndex()) {
                rect.set(0f, i * rowH + 3f * d, width.toFloat(), (i + 1) * rowH - 3f * d)
                paint.color = if (i == lit) palette.accent else palette.surfaceHigh
                canvas.drawRoundRect(rect, 12f * d, 12f * d, paint)
                text.color = if (i == lit) palette.onAccent else palette.onSurface
                canvas.drawText(s, 14f * d, rect.centerY() - (text.ascent() + text.descent()) / 2f, text)
            }
            if (!still && isShown) postInvalidateDelayed(120)
        }
    }

    companion object {
        const val EXTRA_CARD = "card"
        private const val STATE_CARD = "card"
        private const val CARDS = 4
        private const val REQ_MIC = 51
        private const val REQ_NOTIFY = 52
    }
}
