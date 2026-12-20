package dev.zenithblue.freefall.exec

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.net.Inbound
import dev.zenithblue.freefall.ui.Settings
import java.io.File
import java.security.SecureRandom

/**
 * The harness's side of the on-device executor: decides whether one should run (Settings →
 * Executor, docs/08 §8), starts and stops its process with the session, and remembers what it
 * last said about itself for the Home and Settings screens.
 */
class ExecutorHost(private val h: Harness) {
    val store = ModelStore(File(h.service.filesDir, MODELS_DIR))

    /** off, starting, loading, ready or unavailable. */
    @Volatile
    var state: String = "off"
        private set

    @Volatile
    var detail: String = ""
        private set

    @Volatile
    var model: String = ""
        private set

    @Volatile
    var lastStep: Inbound.ExecStep? = null
        private set

    private val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private var bound = false
    private var subgoals = 0

    @Volatile
    private var waitingSubgoal: String? = null
    private var waitingSinceMs = 0L
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit

        // The executor's process died (a native crash, or the system needed the memory).
        // Android starts it again by itself for a binding that is still held.
        override fun onServiceDisconnected(name: ComponentName?) {
            state = "starting"
            detail = "The executor stopped and is starting again."
            h.timeline.add("exec", "the executor's process is gone; Android restarts it")
        }
    }

    /** True while an executor process is asked for, whether or not it is ready yet. */
    val active: Boolean get() = bound

    /** Starts or stops the executor so that it matches the setting, the model and the session. */
    @Synchronized
    fun sync() {
        val plan = plan(h.settings.executor, store.present(), systemText() != null)
        val want = h.sessionOpen && plan.run
        if (want && !bound) {
            h.local.executorToken = token
            h.local.sync(true)
            val intent = Intent(h.service, ExecutorService::class.java)
                .putExtra(ExecutorService.EXTRA_PORT, Settings.LOCAL_PORT)
                .putExtra(ExecutorService.EXTRA_TOKEN, token)
                .putExtra(ExecutorService.EXTRA_MODEL, store.modelFile.absolutePath)
                .putExtra(ExecutorService.EXTRA_SYSTEM, systemText().orEmpty())
            bound = try {
                h.service.bindService(intent, connection, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            } catch (e: Exception) {
                false
            }
            state = if (bound) "starting" else "unavailable"
            detail = if (bound) "Starting…" else "The executor's process could not be started."
            h.timeline.add("exec", if (bound) "on-device executor starting" else "on-device executor could not be started")
        } else if (!want && bound) {
            stop()
        }
        if (!bound) {
            state = if (plan.problem.isEmpty()) "off" else "unavailable"
            detail = plan.problem
            h.local.executorToken = ""
            h.local.sync(h.sessionOpen)
        }
    }

    @Synchronized
    fun stop() {
        if (bound) {
            try {
                h.service.unbindService(connection)
            } catch (e: Exception) {
                // already gone
            }
            bound = false
            h.timeline.add("exec", "on-device executor stopped; the model is unloaded")
        }
        state = "off"
        detail = ""
        h.local.executorToken = ""
    }

    /** After a new model was installed or deleted: start again with what is there now. */
    fun restart() {
        stop()
        sync()
    }

    fun onStatus(m: Inbound.ExecStatus) {
        if (!bound) return
        state = m.state
        detail = m.detail
        if (m.model.isNotEmpty()) model = m.model
        h.timeline.add("exec", "${m.state}: ${m.detail}" + if (m.model.isNotEmpty()) " (${m.model})" else "")
        // A subgoal that came while the model was still loading is handed over now.
        val waiting = waitingSubgoal
        if (m.state == "ready" && waiting != null) {
            waitingSubgoal = null
            if (android.os.SystemClock.elapsedRealtime() - waitingSinceMs <= WAITING_SUBGOAL_MS) h.local.broadcast(waiting)
        }
    }

    /**
     * A subgoal for the executor, from a planner, a test client or the bar. Starts the
     * executor if it should run and does not yet (the model may have been installed a moment
     * ago). False when no executor runs on this phone.
     */
    fun submit(sg: String, subgoal: String, goal: String): Boolean {
        if (!bound) sync()
        if (!bound) return false
        val json = dev.zenithblue.freefall.net.Protocol.subgoal(sg, subgoal, goal)
        if (state == "ready") {
            h.local.broadcast(json)
        } else {
            waitingSubgoal = json
            waitingSinceMs = android.os.SystemClock.elapsedRealtime()
        }
        return true
    }

    fun onStep(m: Inbound.ExecStep) {
        lastStep = m
    }

    /** A request the user typed, when no planner is connected: the request is goal and subgoal. */
    fun onUserText(text: String): Boolean {
        if (!bound || h.controller.connected) return false
        return submit("u${++subgoals}", text, text)
    }

    /** One line for the Home and Settings screens. */
    fun line(): String {
        val step = lastStep
        val last = if (step != null) " · last step ${"%.0f".format(step.totalMs)} ms" else ""
        return when (state) {
            "ready" -> "On-device: ${model.substringBefore(" | ").ifEmpty { ModelStore.MODEL_NAME }}$last"
            "loading", "starting" -> "On-device: loading the model…"
            "unavailable" -> "On-device: not available. $detail"
            else -> when (h.settings.executor) {
                "cloud" -> "Cloud: the controller decides every step"
                "auto" -> "Auto: no model on this phone, so the controller decides every step"
                else -> "On-device: off"
            }
        }
    }

    fun systemText(): String? {
        val shipped = try {
            h.service.assets.open(ModelStore.SYSTEM_NAME).use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (e: Exception) {
            null
        }
        return store.systemText(shipped)
    }

    class Plan(val run: Boolean, val problem: String)

    companion object {
        const val MODELS_DIR = "models"

        /** A subgoal waits this long for the model to finish loading. */
        const val WAITING_SUBGOAL_MS = 60_000L

        /**
         * On-device: run, and say what is missing when it cannot. Auto: run when everything is
         * there, otherwise leave every step to the controller without complaint. Cloud: never.
         */
        fun plan(setting: String, modelPresent: Boolean, systemPresent: Boolean): Plan {
            if (setting == "cloud") return Plan(false, "")
            val missing = when {
                !modelPresent -> "No model is installed. Install it under Developer → On-device model."
                !systemPresent -> "The executor's system text (${ModelStore.SYSTEM_NAME}) is not in this build and was not imported."
                else -> ""
            }
            return if (missing.isEmpty()) Plan(true, "") else Plan(false, if (setting == "device") missing else "")
        }
    }
}
