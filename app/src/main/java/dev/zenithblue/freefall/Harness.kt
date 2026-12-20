package dev.zenithblue.freefall

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.zenithblue.freefall.a11y.EventBuffer
import dev.zenithblue.freefall.a11y.FreefallA11yService
import dev.zenithblue.freefall.act.ActionDispatcher
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.arbiter.TouchArbiter
import dev.zenithblue.freefall.bench.LatencyLog
import dev.zenithblue.freefall.log.Timeline
import dev.zenithblue.freefall.net.ControllerClient
import dev.zenithblue.freefall.net.LocalServer
import dev.zenithblue.freefall.net.MessageRouter
import dev.zenithblue.freefall.net.Protocol
import dev.zenithblue.freefall.overlay.OverlayController
import dev.zenithblue.freefall.safety.ConfirmCoordinator
import dev.zenithblue.freefall.safety.SafetyGateT1
import dev.zenithblue.freefall.safety.SafetyRules
import dev.zenithblue.freefall.state.StateHub
import dev.zenithblue.freefall.ui.MainActivity
import dev.zenithblue.freefall.ui.Settings

/**
 * Everything that lives as long as the accessibility service is connected. One instance,
 * reachable through [instance] so the activities can show status and start a benchmark.
 */
class Harness(val service: FreefallA11yService) : TouchArbiter.Listener {
    val settings = Settings(service)
    val timeline = Timeline(nowNs = { SystemClock.elapsedRealtimeNanos() })
    val arbiter = TouchArbiter({ SystemClock.elapsedRealtimeNanos() })
    val eventBuffer = EventBuffer(settings.debounceMs)
    val router = MessageRouter(this)
    val hub = StateHub { json -> router.broadcast(json) }
    val safety = SafetyGateT1(loadRules(), denylist = { denylist })

    /** Accessibility window ids of our own overlay windows; their events are not screen changes. */
    val ownWindowIds: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val overlay = OverlayController(service, this)
    val confirm = ConfirmCoordinator(overlay)
    val dispatcher = ActionDispatcher(this)
    val controller = ControllerClient(this)
    val local = LocalServer(this)
    val latencyLog = LatencyLog(service)

    /** Cached copy of the denylist; refreshed from the settings screen. */
    @Volatile
    var denylist: Set<String> = settings.denylist

    fun start() {
        // Debug builds mirror the timeline to logcat, so tools/device_test.py can follow it.
        if (BuildConfig.DEBUG) timeline.sink = { e -> Log.i(LOG_TAG, "${e.tag}: ${e.message}") }
        arbiter.eventPauseEnabled = settings.eventPause
        arbiter.addListener(this)
        overlay.attach()
        overlay.setState(arbiter.state)
        controller.connect()
        if (settings.localServerEnabled) local.start()
        timeline.add("service", "connected")
    }

    fun shutdown() {
        arbiter.removeListener(this)
        dispatcher.shutdown()
        controller.close()
        local.stop()
        overlay.detach()
        timeline.add("service", "disconnected")
    }

    /** Re-reads the settings after the user changed them in the app. */
    fun applySettings() {
        denylist = settings.denylist
        arbiter.eventPauseEnabled = settings.eventPause
        eventBuffer.debounceMs = settings.debounceMs
        controller.connect()
        if (settings.localServerEnabled) local.start() else local.stop()
    }

    fun helloJson(): String {
        val size = service.displaySize()
        return Protocol.hello(
            device = "${Build.MODEL} / API ${Build.VERSION.SDK_INT}",
            app = BuildConfig.VERSION_NAME,
            w = size.width,
            h = size.height,
            token = settings.token,
        )
    }

    fun openMainActivity() {
        try {
            arbiter.markSelf(1000)
            service.startActivity(
                Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            timeline.add("ui", "could not open the app: ${e.javaClass.simpleName}")
        }
    }

    // ---- TouchArbiter.Listener ---------------------------------------------------------

    override fun onPaused(tNs: Long) {
        dispatcher.cancelAll("paused")
        router.broadcast(Protocol.paused("user", tNs))
        overlay.setState(AgentState.PAUSED_BY_USER)
        timeline.add(tNs, "arbiter", "paused by user (${arbiter.lastPauseCause})")
    }

    override fun onResumed(tNs: Long) {
        router.broadcast(Protocol.resumed(tNs))
        overlay.setState(AgentState.RUNNING)
        timeline.add(tNs, "arbiter", "resumed")
    }

    override fun onStopped(by: String) {
        dispatcher.cancelAll("stopped")
        router.broadcast(Protocol.stopped(by))
        overlay.setState(AgentState.STOPPED)
        timeline.add("arbiter", "stopped by $by")
    }

    private fun loadRules(): SafetyRules = try {
        service.resources.openRawResource(R.raw.safety_rules).bufferedReader().use { SafetyRules.parse(it.readText()) }
    } catch (e: Exception) {
        SafetyRules.DEFAULT
    }

    companion object {
        const val LOG_TAG = "Freefall"

        @Volatile
        var instance: Harness? = null
    }
}
