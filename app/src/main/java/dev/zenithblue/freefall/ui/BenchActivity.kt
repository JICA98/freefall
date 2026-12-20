package dev.zenithblue.freefall.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.R
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.bench.BenchRow
import dev.zenithblue.freefall.bench.BenchStats
import dev.zenithblue.freefall.bench.LatencyLog
import dev.zenithblue.freefall.bench.ReactBench
import dev.zenithblue.freefall.net.Protocol
import kotlin.random.Random

/**
 * Reaction benchmark screen (spec 03 §12, docs/05). Native variant: a Button that appears
 * after a random 2–5 s. WebView variant: assets/react.html, an exact copy of
 * docs/bench/react.html. Also holds the "Send" button that exercises the confirm sheet.
 */
class BenchActivity : Activity(), ReactBench.Ui {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var tvStatus: TextView
    private lateinit var tvResults: TextView
    private lateinit var tvWaiting: TextView
    private lateinit var btnTarget: Button
    private lateinit var nativeStage: View
    private lateinit var web: WebView

    private var savedDebounce = -1L

    /** Text of the results view. Set as a whole: TextView.append would turn it into an editable field. */
    private val results = StringBuilder()
    private var variant = "native"

    private val showTarget = Runnable {
        // Only the button changes (docs/05). Android sends the first content change of a window
        // at once and holds back the following ones for 100 ms, so changing another view first
        // would delay the news about TARGET by that long.
        btnTarget.visibility = View.VISIBLE
        ReactBench.onVisible(SystemClock.elapsedRealtimeNanos())
        handler.postDelayed(trialTimeout, TRIAL_TIMEOUT_MS)
    }
    private val trialTimeout = Runnable { ReactBench.onTimeout() }
    private val nextTrial = Runnable { beginTrial() }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bench)
        tvStatus = findViewById(R.id.tvStatus)
        tvResults = findViewById(R.id.tvResults)
        tvWaiting = findViewById(R.id.tvWaiting)
        btnTarget = findViewById(R.id.btnTarget)
        nativeStage = findViewById(R.id.nativeStage)
        web = findViewById(R.id.web)

        btnTarget.setOnClickListener {
            val t = SystemClock.elapsedRealtimeNanos()
            btnTarget.visibility = View.INVISIBLE
            tvWaiting.text = "done"
            ReactBench.onClicked(t)
        }
        findViewById<Button>(R.id.btnB1).setOnClickListener { startRun("native", "local", 100, DEFAULT_TRIALS) }
        findViewById<Button>(R.id.btnB2).setOnClickListener { startRun("native", "local", 30, DEFAULT_TRIALS) }
        findViewById<Button>(R.id.btnB3).setOnClickListener { startRun("native", "remote", 100, DEFAULT_TRIALS) }
        findViewById<Button>(R.id.btnB4).setOnClickListener { startRun("webview", "local", 100, DEFAULT_TRIALS) }
        findViewById<Button>(R.id.btnStopRun).setOnClickListener { stopRun("Run stopped.") }
        findViewById<Button>(R.id.btnSend).setOnClickListener {
            Harness.instance?.timeline?.add("bench", "Send test button clicked")
            Toast.makeText(this, "Send test button clicked (nothing was sent)", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnBenchExport).setOnClickListener {
            val log = Harness.instance?.latencyLog ?: LatencyLog(this)
            DeveloperActivity.shareFiles(this, if (log.file.exists()) listOf(log.file) else emptyList())
        }

        web.settings.javaScriptEnabled = true
        // The page is a bundled asset; this WebView must never touch the network or other files.
        web.settings.blockNetworkLoads = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.addJavascriptInterface(Bridge(), "FreefallBench")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                view?.evaluateJavascript(HOOK_JS, null)
            }
        }
        handleStartIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleStartIntent(intent)
    }

    /** `bench_start` from the controller arrives as an intent with extras. */
    private fun handleStartIntent(intent: Intent) {
        val v = intent.getStringExtra(EXTRA_VARIANT) ?: return
        val mode = intent.getStringExtra(EXTRA_MODE) ?: "remote"
        val n = intent.getIntExtra(EXTRA_N, DEFAULT_TRIALS)
        val asked = intent.getIntExtra(EXTRA_DEBOUNCE, -1)
        intent.removeExtra(EXTRA_VARIANT)
        handler.postDelayed({
            val debounce = if (asked > 0) asked.toLong() else Harness.instance?.settings?.debounceMs ?: 100
            startRun(v, mode, debounce, n, byUser = false)
        }, 500)
    }

    private fun startRun(variant: String, mode: String, debounceMs: Long, trials: Int, byUser: Boolean = true) {
        val h = Harness.instance
        if (h == null) {
            tvStatus.text = "Enable the Freefall accessibility service first."
            return
        }
        if (mode == "remote" && !h.controller.connected && h.local.clients == 0) {
            tvStatus.text = "Remote mode needs a connected controller (tools/controller.py bench)."
            h.timeline.add("bench", "run not started: no controller connected")
            return
        }
        stopRun(null)
        this.variant = variant
        savedDebounce = h.eventBuffer.debounceMs
        h.eventBuffer.debounceMs = debounceMs
        if (byUser) {
            // The tap that started the run paused the agent; starting a run is an explicit go.
            h.arbiter.resumeByUser()
        } else if (h.arbiter.state != AgentState.RUNNING) {
            // A run asked for by the controller never overrides the user.
            h.eventBuffer.debounceMs = savedDebounce
            savedDebounce = -1L
            tvStatus.text = "The agent is ${h.arbiter.state.name}. Tap the pill or send resume, then start the run again."
            h.timeline.add("bench", "run not started: agent is ${h.arbiter.state.name}")
            h.router.broadcast(Protocol.error("bench_start refused: agent is ${h.arbiter.state.name.lowercase()}"))
            return
        }
        val run = ReactBench.Run("r${System.currentTimeMillis() / 1000}", variant, mode, trials, debounceMs)
        ReactBench.start(run, this)
        h.timeline.add("bench", "run ${run.id} started: $variant $mode debounce=${debounceMs}ms n=$trials")
        results.setLength(0)
        tvResults.text = ""
        tvStatus.text = "Run ${run.id}: $variant, $mode, debounce $debounceMs ms, $trials trials. Hands off the screen."
        nativeStage.visibility = if (variant == "native") View.VISIBLE else View.GONE
        web.visibility = if (variant == "webview") View.VISIBLE else View.GONE
        handler.postDelayed(nextTrial, 500)
    }

    private fun beginTrial() {
        if (!ReactBench.active) return
        Harness.instance?.arbiter?.markSelf(1000) // resetting the stage is our own doing
        ReactBench.beginTrial()
        if (variant == "native") {
            btnTarget.visibility = View.INVISIBLE
            tvWaiting.setText(R.string.bench_waiting)
            handler.postDelayed(showTarget, Random.nextLong(MIN_DELAY_MS, MAX_DELAY_MS + 1))
        } else {
            // The page shows its own TARGET after 2–5 s and reports it through the bridge.
            web.loadUrl(PAGE)
            handler.postDelayed(trialTimeout, MAX_DELAY_MS + TRIAL_TIMEOUT_MS)
        }
    }

    private fun stopRun(message: String?) {
        handler.removeCallbacks(showTarget)
        handler.removeCallbacks(trialTimeout)
        handler.removeCallbacks(nextTrial)
        ReactBench.abort()
        restoreDebounce()
        if (::btnTarget.isInitialized) btnTarget.visibility = View.INVISIBLE
        if (message != null) tvStatus.text = message
    }

    private fun restoreDebounce() {
        if (savedDebounce > 0) Harness.instance?.eventBuffer?.debounceMs = savedDebounce
        savedDebounce = -1L
    }

    override fun onDestroy() {
        stopRun(null)
        web.destroy()
        super.onDestroy()
    }

    // ---- ReactBench.Ui -----------------------------------------------------------------

    override fun onTrial(row: BenchRow, done: Int, total: Int) {
        handler.post {
            handler.removeCallbacks(trialTimeout)
            val ms = if (row.ok) "${(row.tClicked - row.tVisible) / 1_000_000} ms" else "failed"
            results.append("trial ${row.trial}: $ms\n")
            tvResults.text = results.toString()
            if (done < total) handler.postDelayed(nextTrial, 300)
        }
    }

    override fun onFinished(run: ReactBench.Run, rows: List<BenchRow>) {
        handler.post {
            restoreDebounce()
            val used = BenchStats.usable(rows)
            tvStatus.text = "Run ${run.id} finished. Rows are in logs/bench.csv (Export CSV)."
            results.append("\n").append(BenchStats.format(BenchStats.derive(rows), used.size, rows.size))
            tvResults.text = results.toString()
        }
    }

    /** Called by the hook script inside react.html; runs on a WebView thread. */
    private inner class Bridge {
        @JavascriptInterface
        fun visible() {
            ReactBench.onVisible(SystemClock.elapsedRealtimeNanos())
        }

        @JavascriptInterface
        fun clicked() {
            ReactBench.onClicked(SystemClock.elapsedRealtimeNanos())
        }
    }

    companion object {
        const val EXTRA_VARIANT = "variant"
        const val EXTRA_MODE = "mode"
        const val EXTRA_N = "n"
        const val EXTRA_DEBOUNCE = "debounce_ms"
        const val DEFAULT_TRIALS = 30
        const val MIN_DELAY_MS = 2000L
        const val MAX_DELAY_MS = 5000L
        const val TRIAL_TIMEOUT_MS = 8000L
        private const val PAGE = "file:///android_asset/react.html"

        /**
         * react.html stays an exact copy of docs/bench/react.html; this hook, injected after
         * load, tells the app when the page shows TARGET and when its click handler ran.
         */
        private const val HOOK_JS =
            "(function(){var b=document.getElementById('b');if(!b||b.__ff)return;b.__ff=1;" +
                "new MutationObserver(function(){if(b.style.display==='block'){FreefallBench.visible();}})" +
                ".observe(b,{attributes:true,attributeFilter:['style']});" +
                "b.addEventListener('click',function(){FreefallBench.clicked();});})();"
    }
}
