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
import dev.zenithblue.freefall.exec.ExecutorHost
import dev.zenithblue.freefall.net.LocalServer
import dev.zenithblue.freefall.net.MessageRouter
import dev.zenithblue.freefall.net.Protocol
import dev.zenithblue.freefall.overlay.OverlayController
import dev.zenithblue.freefall.safety.AskCoordinator
import dev.zenithblue.freefall.safety.ConfirmCoordinator
import dev.zenithblue.freefall.safety.SafetyGateT1
import dev.zenithblue.freefall.safety.SafetyRules
import dev.zenithblue.freefall.state.StateHub
import dev.zenithblue.freefall.notify.SessionNotification
import dev.zenithblue.freefall.task.TaskLog
import dev.zenithblue.freefall.ui.HomeActivity
import dev.zenithblue.freefall.ui.SettingsActivity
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
    val ask = AskCoordinator(overlay)
    val dispatcher = ActionDispatcher(this)
    val controller = ControllerClient(this)
    val local = LocalServer(this)
    val executor = ExecutorHost(this)
    val latencyLog = LatencyLog(service)
    val notification = SessionNotification(service)
    val taskLog = TaskLog().also { it.load(settings.taskLog) }

    /** False after "Close Freefall": no bar, no notification, no controller, until Start. */
    @Volatile
    var sessionOpen: Boolean = settings.sessionOpen
        private set

    /** Cached copy of the denylist; refreshed from the settings screen. */
    @Volatile
    var denylist: Set<String> = settings.denylist

    fun start() {
        // Debug builds mirror the timeline to logcat, so tools/device_test.py can follow it.
        if (BuildConfig.DEBUG) timeline.sink = { e -> Log.i(LOG_TAG, "${e.tag}: ${e.message}") }
        arbiter.eventPauseEnabled = settings.eventPause
        arbiter.addListener(this)
        if (sessionOpen) {
            overlay.attach()
            overlay.setState(arbiter.state)
            notification.show(BAR_READY, arbiter.state)
            controller.connect()
            local.sync(true)
            executor.sync()
        } else {
            arbiter.stop("closed")
        }
        timeline.add("service", if (sessionOpen) "connected" else "connected, session closed")
        // First run: the user is in the system's accessibility settings right now, having just
        // switched the service on. Bring the setup cards back so the next step is in front of them.
        if (!settings.onboarded) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    service.packageManager.getLaunchIntentForPackage(service.packageName)?.let {
                        arbiter.markSelf(1500)
                        service.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                } catch (e: Exception) {
                    timeline.add("ui", "could not bring the setup cards back: ${e.javaClass.simpleName}")
                }
            }, 700)
        }
    }

    fun shutdown() {
        arbiter.removeListener(this)
        dispatcher.shutdown()
        controller.close()
        executor.stop()
        local.stop()
        overlay.detach()
        notification.cancel()
        timeline.add("service", "disconnected")
    }

    // ---- the session (docs/08 §5 and §7) -------------------------------------------------

    /** Start Freefall: the bar, the notification and the controller come back. */
    fun openSession() {
        if (!sessionOpen) {
            sessionOpen = true
            settings.sessionOpen = true
            overlay.attach()
            controller.connect()
            local.sync(true)
            executor.sync()
            timeline.add("session", "opened")
        }
        arbiter.resumeByUser()
        overlay.setState(arbiter.state)
        notification.show(BAR_READY, arbiter.state)
    }

    /** Close Freefall: ends the session. The accessibility service itself stays switched on. */
    fun closeSession(by: String) {
        if (!sessionOpen) return
        arbiter.stop("user")
        sessionOpen = false
        settings.sessionOpen = false
        overlay.detach()
        notification.cancel()
        controller.close()
        executor.stop()   // unloads the model (docs/09 §3)
        local.stop()
        timeline.add("session", "closed from the $by")
    }

    /** Stop: ends the task, keeps the session (the bar, the last reply and the drawings stay). */
    fun stopTask(by: String) {
        timeline.add("session", "stop pressed on the $by")
        arbiter.stop("user")
    }

    /** The Quick Settings tile was tapped at [tNs]. */
    fun onTile(tNs: Long) {
        if (!sessionOpen) {
            openSession()
            overlay.expand(tNs)
        } else if (overlay.isExpanded && arbiter.state == AgentState.RUNNING) {
            // A second tap while the bar is open is Stop (docs/08 §5 lists the tile as a way to stop).
            stopTask("tile")
        } else {
            overlay.expand(tNs)
        }
    }

    /** The user sent [text] from the bar. A request from the user also restarts a stopped or paused agent. */
    fun onUserText(text: String) {
        val now = SystemClock.elapsedRealtimeNanos()
        if (arbiter.state != AgentState.RUNNING) arbiter.resumeByUser()
        taskLog.onUserText(text, System.currentTimeMillis())
        router.broadcast(Protocol.userText(text, now))
        // With no planner connected, the on-device executor takes the request as it is.
        if (executor.onUserText(text)) timeline.add(now, "exec", "the request went to the on-device executor as its subgoal")
        timeline.add(now, "bar", "user_text sent (${text.length} characters)")
    }

    @Volatile
    private var lastBarStatus = ""

    /** The bar's status line changed; the notification shows the same words. */
    fun onBarStatus(line: String) {
        if (line == lastBarStatus) return
        lastBarStatus = line
        if (sessionOpen) notification.show(line, arbiter.state)
    }

    fun openSettings() {
        try {
            arbiter.markSelf(1000)
            service.startActivity(Intent(service, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            timeline.add("ui", "could not open settings: ${e.javaClass.simpleName}")
        }
    }

    /** Re-reads the settings after the user changed them in the app. */
    fun applySettings() {
        denylist = settings.denylist
        arbiter.eventPauseEnabled = settings.eventPause
        eventBuffer.debounceMs = settings.debounceMs
        overlay.applySettings()
        if (!sessionOpen) return
        controller.connect()
        executor.sync()
        local.sync(true)
    }

    fun helloJson(): String {
        val size = service.displaySize()
        return Protocol.hello(
            device = "${Build.MODEL} / API ${Build.VERSION.SDK_INT}",
            app = BuildConfig.VERSION_NAME,
            w = size.width,
            h = size.height,
            token = settings.token,
            instructions = settings.customInstructions,
            executor = sessionOpen && ExecutorHost.plan(settings.executor, executor.store.present()).run,
        )
    }

    fun openHome() {
        try {
            arbiter.markSelf(1000)
            service.startActivity(
                Intent(service, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
        refreshTile()
    }

    override fun onStopped(by: String) {
        dispatcher.cancelAll("stopped")
        router.broadcast(Protocol.stopped(by))
        overlay.setState(AgentState.STOPPED)
        taskLog.onStop(System.currentTimeMillis())
        settings.taskLog = taskLog.save()
        timeline.add("arbiter", "stopped by $by")
        refreshTile()
    }

    /** The Quick Settings tile says what its next tap does; have System UI ask it again. */
    private fun refreshTile() {
        try {
            android.service.quicksettings.TileService.requestListeningState(
                service, android.content.ComponentName(service, dev.zenithblue.freefall.ui.FreefallTileService::class.java),
            )
        } catch (e: Exception) {
            // The tile is not added, or System UI is busy: it refreshes the next time it is shown.
        }
    }

    private fun loadRules(): SafetyRules = try {
        service.resources.openRawResource(R.raw.safety_rules).bufferedReader().use { SafetyRules.parse(it.readText()) }
    } catch (e: Exception) {
        SafetyRules.DEFAULT
    }

    companion object {
        const val LOG_TAG = "Freefall"
        const val BAR_READY = "Ready"

        @Volatile
        var instance: Harness? = null
    }
}
