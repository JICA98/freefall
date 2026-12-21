package dev.zenithblue.freefall.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings as SystemSettings
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.R
import dev.zenithblue.freefall.a11y.EventBuffer
import dev.zenithblue.freefall.bench.LatencyLog
import dev.zenithblue.freefall.capture.FrameCapture
import dev.zenithblue.freefall.capture.ProjectionService
import java.io.File

/**
 * Everything the M1 main screen had (spec 03 §13), now behind the Developer switch in
 * Settings (docs/08 §8): controller, local server, event pause, debounce, capture, benchmark,
 * logs and the timeline.
 */
class DeveloperActivity : Activity() {
    private lateinit var settings: Settings
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1000)
        }
    }

    private lateinit var tvService: TextView
    private lateinit var tvOverlay: TextView
    private lateinit var tvConn: TextView
    private lateinit var tvLocal: TextView
    private lateinit var tvDebounce: TextView
    private lateinit var tvCapture: TextView
    private lateinit var tvAgent: TextView
    private lateinit var tvTimeline: TextView
    private lateinit var btnCapture: Button
    private lateinit var tvModel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_developer)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        settings = Settings(this)

        tvService = findViewById(R.id.tvService)
        tvOverlay = findViewById(R.id.tvOverlay)
        tvConn = findViewById(R.id.tvConn)
        tvLocal = findViewById(R.id.tvLocal)
        tvDebounce = findViewById(R.id.tvDebounce)
        tvCapture = findViewById(R.id.tvCapture)
        tvAgent = findViewById(R.id.tvAgent)
        tvTimeline = findViewById(R.id.tvTimeline)
        btnCapture = findViewById(R.id.btnCapture)

        findViewById<Button>(R.id.btnA11y).setOnClickListener {
            startActivity(Intent(SystemSettings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        val etUrl = findViewById<EditText>(R.id.etUrl)
        val etToken = findViewById<EditText>(R.id.etToken)
        etUrl.setText(settings.controllerUrl)
        etToken.setText(settings.token)
        findViewById<Button>(R.id.btnSave).setOnClickListener {
            val url = etUrl.text.toString().trim()
            if (url.isNotEmpty() && !Settings.isValidControllerUrl(url)) {
                toast("The URL must start with ws:// or wss://")
                return@setOnClickListener
            }
            settings.controllerUrl = url
            settings.token = etToken.text.toString()
            apply()
            toast(if (url.isEmpty()) "Controller cleared" else "Saved")
        }

        val swLocal = findViewById<Switch>(R.id.swLocal)
        swLocal.isChecked = settings.localServerEnabled
        swLocal.setOnCheckedChangeListener { _, on ->
            settings.localServerEnabled = on
            apply()
        }

        val swEventPause = findViewById<Switch>(R.id.swEventPause)
        swEventPause.isChecked = settings.eventPause
        swEventPause.setOnCheckedChangeListener { _, on ->
            settings.eventPause = on
            apply()
        }

        val sb = findViewById<SeekBar>(R.id.sbDebounce)
        sb.progress = (settings.debounceMs - EventBuffer.MIN_DEBOUNCE_MS).toInt()
        showDebounce(settings.debounceMs)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                showDebounce(progress + EventBuffer.MIN_DEBOUNCE_MS)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                settings.debounceMs = (seekBar?.progress ?: 70) + EventBuffer.MIN_DEBOUNCE_MS
                apply()
            }
        })

        val etDeny = findViewById<EditText>(R.id.etDeny)
        etDeny.setText(settings.denylist.sorted().joinToString(", "))
        findViewById<Button>(R.id.btnDeny).setOnClickListener {
            settings.denylist = Settings.parseDenylist(etDeny.text.toString())
            apply()
            toast("Denylist saved")
        }

        btnCapture.setOnClickListener {
            if (FrameCapture.ready) {
                ProjectionService.stop(this)
                FrameCapture.release()
                render()
            } else {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                @Suppress("DEPRECATION")
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
            }
        }

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            Harness.instance?.arbiter?.resumeByUser() ?: toast("Enable the accessibility service first")
            render()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            Harness.instance?.arbiter?.stop("user")
            render()
        }
        findViewById<Button>(R.id.btnBench).setOnClickListener {
            startActivity(Intent(this, BenchActivity::class.java))
        }
        findViewById<Button>(R.id.btnExport).setOnClickListener { exportLogs() }
        tvModel = findViewById(R.id.tvModel)
        findViewById<Button>(R.id.btnModel).setOnClickListener { startActivity(Intent(this, ModelActivity::class.java)) }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                ProjectionService.start(this, resultCode, data)
            } else {
                toast("Screen capture was not allowed")
            }
        }
    }

    private fun apply() {
        Harness.instance?.applySettings()
        render()
    }

    private fun showDebounce(ms: Long) {
        tvDebounce.text = getString(R.string.section_debounce) + ": $ms ms"
    }

    /** setText fires an accessibility event even for the same text; skip it when nothing changed. */
    private fun TextView.show(value: CharSequence) {
        if (text.toString() != value.toString()) text = value
    }

    private fun render() {
        val h = Harness.instance
        if (h == null) {
            tvService.show("Off. Turn on “Freefall agent” in accessibility settings.")
            tvOverlay.show("Overlay: off")
            tvConn.show("Connection: service is off")
            tvLocal.show("")
            tvAgent.show("Agent: service is off")
            tvTimeline.show("")
            tvModel.show("Freefall is not running.")
        } else {
            tvService.show("On")
            tvModel.show(h.executor.line())
            tvOverlay.show("Overlay: ${h.overlay.status}")
            tvConn.show("Connection: ${h.controller.status}")
            tvLocal.show("Local server: ${h.local.status}" + if (h.local.clients > 0) " · ${h.local.clients} client(s)" else "")
            tvAgent.show("Agent: ${h.arbiter.state.name}")
            val sb = StringBuilder()
            for (e in h.timeline.last(20)) {
                sb.append(e.tNs / 1_000_000).append(' ').append(e.tag).append(' ').append(e.message).append('\n')
            }
            tvTimeline.show(sb)
        }
        val capturing = FrameCapture.ready
        tvCapture.show(if (capturing) "Allowed for this session. Frames are taken only on get_frame." else "Not allowed. get_frame answers no_consent.")
        val label = getString(if (capturing) R.string.stop_capture else R.string.allow_capture)
        if (btnCapture.text.toString() != label) btnCapture.text = label
    }

    /** Shares logs/bench.csv and the timeline as CSV through the system share sheet. */
    private fun exportLogs() {
        val log = Harness.instance?.latencyLog ?: LatencyLog(this)
        val files = ArrayList<File>()
        if (log.file.exists()) files.add(log.file)
        Harness.instance?.let { h -> log.writeSibling("timeline.csv", h.timeline.toCsv())?.let { files.add(it) } }
        shareFiles(this, files)
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQ_CAPTURE = 41

        fun shareFiles(activity: Activity, files: List<File>) {
            if (files.isEmpty()) {
                Toast.makeText(activity, "Nothing to export yet", Toast.LENGTH_SHORT).show()
                return
            }
            val authority = activity.packageName + ".files"
            val uris = ArrayList(files.map { FileProvider.getUriForFile(activity, authority, it) })
            val send = Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType("text/csv")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            activity.startActivity(Intent.createChooser(send, "Export Freefall logs"))
        }
    }
}
