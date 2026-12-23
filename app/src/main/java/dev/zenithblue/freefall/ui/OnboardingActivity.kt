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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.exec.ModelDownload
import dev.zenithblue.freefall.exec.ModelStore
import dev.zenithblue.freefall.overlay.Palette
import dev.zenithblue.freefall.ui.Ui.show

/**
 * First-run setup in five cards (docs/08 §8.1, and docs/DEVIATIONS.md for the fifth): what
 * Freefall does, the accessibility service, the on-device model (optional, a download), the
 * microphone (optional) and notifications. Every card shows whether its part is done and
 * checks again whenever the user comes back to the app.
 *
 * Each card has a moving picture on top ([HeroView]); the cards slide into one another. With
 * animations switched off in the system settings nothing moves.
 */
class OnboardingActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var sky: Sky
    private lateinit var download: ModelDownload
    private var card = 0
    private var animated = true

    private lateinit var dots: StepDots
    private lateinit var stepLabel: TextView
    private lateinit var hero: HeroView
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var footer: LinearLayout

    // The model card's moving parts; null while another card is up.
    private var modelBox: LinearLayout? = null
    private var modelBar: DownloadBar? = null
    private var modelLine: TextView? = null
    private var modelSub: TextView? = null
    private var modelPhase: ModelDownload.Phase? = null
    private var modelNote = ""
    private var askMetered = false
    private var footerFor = ""

    private val onDownload: (ModelDownload.State) -> Unit = { s -> if (card == CARD_MODEL) showDownload(s) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        title = "Set up Freefall"
        settings = Settings(this)
        val palette = Palette(this, settings.accent, 100)
        sky = Sky(this, palette.accent, palette.onAccent)
        download = ModelDownloads.get(this)
        animated = Sky.animationsOn(this)
        card = (savedInstanceState?.getInt(STATE_CARD) ?: intent.getIntExtra(EXTRA_CARD, 0)).coerceIn(0, CARDS - 1)
        frame()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_CARD, card)
    }

    override fun onResume() {
        super.onResume()
        animated = Sky.animationsOn(this)
        hero.animated = animated
        dots.animated = animated
        download.refresh()
        download.addListener(onDownload)
        build(0)
    }

    override fun onPause() {
        download.removeListener(onDownload)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        build(0)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (card > 0) go(card - 1) else super.onBackPressed()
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
        val from = card
        card = to.coerceAtLeast(0)
        build(if (card > from) 1 else if (card < from) -1 else 0)
    }

    // ---- the frame that stays while the cards change ---------------------------------------

    @Suppress("DEPRECATION")
    private fun frame() {
        // The sky runs behind the status bar and the navigation bar.
        window.statusBarColor = 0
        window.navigationBarColor = 0
        var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        if (!sky.dark) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        window.decorView.systemUiVisibility = flags

        val root = SkyBackdrop(this, sky)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        root.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(14), dp(24), 0)
        }
        dots = StepDots(this, sky, CARDS)
        top.addView(dots, LinearLayout.LayoutParams(0, dp(24), 1f))
        stepLabel = TextView(this).apply {
            textSize = 13f
            setTextColor(sky.inkDim)
        }
        top.addView(stepLabel)
        column.addView(top)

        scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), 0, dp(24), dp(12))
        }
        hero = HeroView(this, sky)
        inner.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(212)))
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        inner.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        scroll.addView(inner, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(20))
        }
        column.addView(footer)
        setContentView(root)
        hero.show(card, false)
        dots.show(card, false)
    }

    // ---- one card --------------------------------------------------------------------------

    /** Shows the card in front. [direction] 1 or -1 slides it in from that side, 0 only refreshes it. */
    private fun build(direction: Int) {
        val slide = direction != 0 && animated
        hero.show(card, slide)
        dots.show(card, slide)
        stepLabel.show("Step ${card + 1} of $CARDS")
        if (!slide) {
            content.animate().cancel()
            content.alpha = 1f
            content.translationX = 0f
            fill()
            if (direction != 0) scroll.scrollTo(0, 0)
            return
        }
        val shift = dp(28).toFloat() * direction
        content.animate().cancel()
        content.animate().alpha(0f).translationX(-shift).setDuration(110).withEndAction {
            fill()
            scroll.scrollTo(0, 0)
            content.translationX = shift
            content.animate().alpha(1f).translationX(0f).setDuration(220).start()
        }.start()
    }

    private fun fill() {
        content.removeAllViews()
        modelBox = null
        modelBar = null
        modelLine = null
        modelSub = null
        modelPhase = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        when (card) {
            0 -> {
                headline("Freefall does things on your phone for you")
                body("Ask in the bar at the edge of your screen, by typing or by voice. Freefall then taps, types and scrolls in your apps while you watch, or points at what to press when you only want to be shown.")
                body("You always win. Touch the screen and it pauses at once. Before it sends, buys or deletes anything it shows you what it is about to press and waits.")
                body("To stop it for good, press volume down twice.")
                footer(done = true, next = "Get started")
            }
            CARD_SERVICE -> {
                val on = Harness.instance != null
                headline("Turn on the accessibility service")
                body("This is how Freefall sees what is on the screen and presses things. Nothing leaves the phone except to the controller you set up yourself.")
                Cards.status(content, sky, on, "The service is on", "The service is off")
                if (!on) {
                    Cards.add(content, Cards.button(this, sky, "Open accessibility settings", Cards.Kind.FILLED) {
                        // A task of its own, so that coming back to Freefall shows Freefall and not the settings page.
                        startActivity(Intent(SystemSettings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    })
                    caption("There, pick “Freefall agent” under downloaded apps and switch it on.", top = 10)
                }
                if (Build.VERSION.SDK_INT >= 33 && !on) {
                    val help = Cards.panel(content, sky, top = 20)
                    Cards.text(help, "Is the switch greyed out?", 15f, sky.ink, bold = true)
                    Cards.text(help, "Android blocks this setting for apps that were not installed from a store. Allow it once:", 13f, sky.inkDim, top = 4)
                    help.addView(RestrictedSteps(this, sky, animated), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(132)).apply { topMargin = dp(10) })
                    Cards.add(help, Cards.button(this, sky, "Open App info", Cards.Kind.TONAL) {
                        startActivity(Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }, top = 12, wide = false)
                }
                footer(done = on, next = if (on) "Next" else "Skip for now")
            }
            CARD_MODEL -> {
                headline("Get the on-device model")
                body("Freefall's own small model picks each tap right on this phone. It is one file of about ${ModelDownload.sizeText(ModelStore.MODEL_BYTES)}, downloaded once and checked before it is used.")
                caption("Optional. Without it Freefall takes its steps from the controller you connect; you can also get the model later in Settings.", top = 10)
                modelBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                content.addView(modelBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                showDownload(download.state)
            }
            CARD_MIC -> {
                val granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                headline("Talk to Freefall (optional)")
                body("With the microphone you can say what you want instead of typing it. You can skip this and type; you can also change your mind later.")
                caption("Voice input is not finished in this version: the bar shows the listening state, and nothing is recorded yet.", top = 10)
                Cards.status(content, sky, granted, "Microphone allowed", "Microphone not allowed", optional = true)
                if (!granted) {
                    Cards.add(content, Cards.button(this, sky, "Allow the microphone", Cards.Kind.FILLED) {
                        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                    })
                }
                footer(done = granted, next = if (granted) "Next" else "Skip")
            }
            else -> {
                val granted = notificationsAllowed()
                headline("Keep Stop within reach")
                body("While Freefall is open it keeps one notification with what it is doing and the buttons Stop and Close, so you can end a task from anywhere.")
                Cards.status(content, sky, granted, "Notifications allowed", "Notifications not allowed")
                if (!granted) {
                    Cards.add(content, Cards.button(this, sky, "Allow notifications", Cards.Kind.TONAL) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
                        } else {
                            startActivity(
                                Intent(SystemSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(SystemSettings.EXTRA_APP_PACKAGE, packageName)
                            )
                        }
                    })
                }
                footer(done = true, next = "Done")
            }
        }
    }

    // ---- the model card --------------------------------------------------------------------

    /** Draws the download as it is now. Rebuilds the buttons only when the phase changed. */
    private fun showDownload(s: ModelDownload.State) {
        val box = modelBox ?: return
        hero.phase = s.phase
        hero.progress = s.fraction
        val going = s.phase == ModelDownload.Phase.RUNNING
        val there = s.phase == ModelDownload.Phase.DONE
        if (going) {
            // A long download with the screen in front: do not let the phone doze off under it.
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        if (s.phase != modelPhase) {
            modelPhase = s.phase
            box.removeAllViews()
            modelBar = null
            modelLine = null
            modelSub = null
            when (s.phase) {
                ModelDownload.Phase.DONE -> Cards.status(box, sky, true, "The model is on this phone", "")
                ModelDownload.Phase.IDLE -> {
                    Cards.status(box, sky, false, "", "Not downloaded yet", optional = true)
                    downloadButton(box, "Download · ${ModelDownload.sizeText(ModelStore.MODEL_BYTES)}")
                }
                ModelDownload.Phase.RUNNING -> {
                    progressRows(box)
                    Cards.add(box, Cards.button(this, sky, "Pause", Cards.Kind.TONAL) { download.pause() }, top = 14, wide = false)
                    Cards.text(box, "You can go on with the setup. The download continues while Freefall is open.", 13f, sky.inkDim, top = 12)
                }
                ModelDownload.Phase.PAUSED -> {
                    progressRows(box)
                    downloadButton(box, "Continue the download")
                }
                ModelDownload.Phase.FAILED -> {
                    progressRows(box)
                    downloadButton(box, "Try again")
                }
            }
            if (!going && !there) {
                if (modelNote.isNotEmpty()) Cards.text(box, modelNote, 13.5f, sky.warn, top = 12)
                if (askMetered) meteredQuestion(box)
            }
            footer(done = going || there, next = if (going || there) "Next" else "Skip")
        }
        modelBar?.let {
            it.fraction = s.fraction
            it.running = going
            it.failed = s.phase == ModelDownload.Phase.FAILED
        }
        modelLine?.show(
            if (s.phase == ModelDownload.Phase.PAUSED) "Paused at ${ModelDownload.progressText(s.done, s.total)}"
            else ModelDownload.progressText(s.done, s.total)
        )
        modelSub?.let {
            val line = when (s.phase) {
                ModelDownload.Phase.RUNNING ->
                    listOf(ModelDownload.speedText(s.bytesPerSecond), ModelDownload.leftText(s.done, s.total, s.bytesPerSecond))
                        .filter { t -> t.isNotEmpty() }.joinToString(" · ").ifEmpty { "Starting…" }
                ModelDownload.Phase.FAILED -> s.message
                else -> ""
            }
            it.show(line)
            it.setTextColor(if (s.phase == ModelDownload.Phase.FAILED) sky.warn else sky.inkDim)
            it.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun progressRows(box: LinearLayout) {
        val bar = DownloadBar(this, sky)
        bar.animated = animated
        box.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply { topMargin = dp(22) })
        modelBar = bar
        modelLine = Cards.text(box, "", 15f, sky.ink, bold = true, top = 10)
        modelSub = Cards.text(box, "", 13f, sky.inkDim, top = 2)
    }

    private fun downloadButton(box: LinearLayout, label: String) {
        Cards.add(box, Cards.button(this, sky, label, Cards.Kind.FILLED) { startDownload(false) })
    }

    /** Checks what a download of this size needs before it starts: a connection, room, and a yes on mobile data. */
    private fun startDownload(meteredOk: Boolean) {
        modelNote = ""
        askMetered = false
        val need = ModelDownload.spaceNeeded(ModelStore.MODEL_BYTES, download.state.done)
        val free = ModelDownloads.freeBytes(this)
        when {
            !ModelDownloads.online(this) -> modelNote = "There is no internet connection right now."
            free < need -> modelNote = "Not enough free space: the download needs ${ModelDownload.sizeText(need)}, and ${ModelDownload.sizeText(free)} are free."
            !meteredOk && ModelDownloads.metered(this) -> askMetered = true
            else -> if (download.start(settings.modelUrl, settings.modelSha256)) return
        }
        // Nothing started: say why, in the card as it is.
        modelPhase = null
        showDownload(download.state)
    }

    private fun meteredQuestion(box: LinearLayout) {
        val panel = Cards.panel(box, sky, top = 14)
        Cards.text(panel, "You are on mobile data", 15f, sky.ink, bold = true)
        Cards.text(panel, "The file is about ${ModelDownload.sizeText(ModelStore.MODEL_BYTES)}. On Wi-Fi it costs you nothing extra.", 13f, sky.inkDim, top = 4)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        panel.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        row.addView(Cards.button(this, sky, "Use mobile data", Cards.Kind.TONAL) { startDownload(true) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        row.addView(
            Cards.button(this, sky, "Wait for Wi-Fi", Cards.Kind.GHOST) {
                askMetered = false
                modelPhase = null
                showDownload(download.state)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginStart = dp(8) },
        )
    }

    // ---- small things ------------------------------------------------------------------------

    private fun headline(text: String) = Cards.text(content, text, 26f, sky.ink, bold = true, top = 4)

    private fun body(text: String) = Cards.text(content, text, 15.5f, sky.inkDim, top = 12)

    private fun caption(text: String, top: Int = 6) = Cards.text(content, text, 13f, sky.inkDim, top = top)

    /**
     * Back and the way on. When the card's own part is [done] the way on is the filled button;
     * while it is not, the card's own action is, and the way on is the quiet one.
     */
    private fun footer(done: Boolean, next: String) {
        val key = "$card/$done/$next"
        if (key == footerFor && footer.childCount > 0) return
        footerFor = key
        footer.removeAllViews()
        if (card > 0) {
            footer.addView(Cards.button(this, sky, "Back", Cards.Kind.GHOST) { go(card - 1) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)))
        }
        val b = Cards.button(this, sky, next, if (done) Cards.Kind.FILLED else Cards.Kind.GHOST) { go(card + 1) }
        footer.addView(b, LinearLayout.LayoutParams(0, dp(52), 1f).apply { if (card > 0) marginStart = dp(12) })
    }

    private fun notificationsAllowed(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun dp(v: Int): Int = Ui.dp(this, v)

    /**
     * The three taps that allow a restricted setting for a sideloaded app, lit up one after
     * the other so the order is clear. Stands still when animations are switched off.
     */
    private class RestrictedSteps(context: Context, private val sky: Sky, private val animated: Boolean) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val steps = listOf("1   Open App info for Freefall", "2   Tap ⋮ at the top right", "3   Tap “Allow restricted settings”")

        init {
            contentDescription = steps.joinToString(". ")
        }

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val rowH = height / steps.size.toFloat()
            val lit = if (!animated) -1 else ((SystemClock.uptimeMillis() / 1300L) % steps.size).toInt()
            text.textSize = 15f * d
            for ((i, s) in steps.withIndex()) {
                rect.set(0f, i * rowH + 3f * d, width.toFloat(), (i + 1) * rowH - 3f * d)
                paint.color = if (i == lit) sky.accent else Palette.withAlpha(sky.inkDim, 36)
                canvas.drawRoundRect(rect, 12f * d, 12f * d, paint)
                text.color = if (i == lit) sky.onAccent else sky.ink
                canvas.drawText(s, 14f * d, rect.centerY() - (text.ascent() + text.descent()) / 2f, text)
            }
            if (animated && isShown) postInvalidateDelayed(120)
        }
    }

    companion object {
        const val EXTRA_CARD = "card"
        const val CARDS = 5
        const val CARD_SERVICE = 1
        const val CARD_MODEL = 2
        const val CARD_MIC = 3
        private const val STATE_CARD = "card"
        private const val REQ_MIC = 51
        private const val REQ_NOTIFY = 52
    }
}
