package dev.zenithblue.freefall.exec

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The on-device executor's own process, `:executor` (docs/09 §3). The harness binds to it
 * while a session is open and on-device is chosen; the binding carries no calls, it only keeps
 * this process alive and as important as the accessibility service. Everything else goes over
 * the harness's local WebSocket server, exactly as for an executor on another machine.
 *
 * A crash in native code takes this process down, not the accessibility service.
 */
class ExecutorService : Service() {
    private val binder = Binder()

    @Volatile
    private var alive = false

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var loop: ExecutorLoop? = null

    @Volatile
    private var engine: LlamaEngine? = null

    /** What arrived before the model was loaded: the newest subgoal and the newest state. */
    private val early = HashMap<String, String>()
    private var lastStatus = ""
    private val client = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()

    override fun onBind(intent: Intent): IBinder {
        if (!alive) {
            alive = true
            val url = "ws://127.0.0.1:${intent.getIntExtra(EXTRA_PORT, 8765)}/?token=${intent.getStringExtra(EXTRA_TOKEN).orEmpty()}"
            val model = intent.getStringExtra(EXTRA_MODEL).orEmpty()
            val system = intent.getStringExtra(EXTRA_SYSTEM).orEmpty()
            connect(url)
            thread(name = "ff-exec-model") { work(model, system) }
        }
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutdown()
        return false
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        if (!alive) return
        alive = false
        loop?.close()
        engine?.cancel()
        socket?.close(1000, null)
        // "Unload on Close": the model's thread frees the model when its loop ends.
    }

    private fun work(model: String, system: String) {
        status("loading", "Loading the model…", "")
        val e = try {
            LlamaEngine.load(model) { SystemClock.elapsedRealtime() }
        } catch (ex: LlamaEngine.Companion.LoadFailed) {
            status("unavailable", ex.message ?: "the model could not be loaded", "")
            return
        } catch (ex: Throwable) {
            status("unavailable", "the model could not be loaded: ${ex.javaClass.simpleName}", "")
            return
        }
        engine = e
        val l = ExecutorLoop(e, system, { send(it) }, { SystemClock.elapsedRealtimeNanos() })
        val waiting: List<String>
        synchronized(early) {
            loop = l
            waiting = listOfNotNull(early["state"], early["subgoal"])
            early.clear()
        }
        status(
            "ready",
            "${e.threads} threads" + (if (e.pinned) ", pinned to the big cores" else ", not pinned") + ", loaded in ${e.loadMs} ms",
            e.description,
        )
        for (text in waiting) l.onMessage(text)
        if (alive) l.runSteps()
        e.unload()
        engine = null
    }

    private fun connect(url: String) {
        if (!alive) return
        socket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // Say again how things stand: the app may have missed it while the socket was down.
                synchronized(early) { if (lastStatus.isNotEmpty()) webSocket.send(lastStatus) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val l = loop
                if (l != null) {
                    l.onMessage(text)
                    return
                }
                synchronized(early) {
                    val late = loop
                    if (late != null) {
                        late.onMessage(text)
                    } else if (text.contains("\"type\":\"subgoal\"")) {
                        early["subgoal"] = text
                    } else if (text.contains("\"type\":\"state\"")) {
                        early["state"] = text
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = retry(url)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = retry(url)
        })
    }

    // The app's server starts a moment after this process, and goes away with the session.
    private fun retry(url: String) {
        if (!alive) return
        thread(name = "ff-exec-retry", isDaemon = true) {
            Thread.sleep(RETRY_MS)
            connect(url)
        }
    }

    private fun send(json: String) {
        socket?.send(json)
    }

    private fun status(state: String, detail: String, model: String) {
        val json = kotlinx.serialization.json.buildJsonObject {
            put("v", kotlinx.serialization.json.JsonPrimitive(1))
            put("type", kotlinx.serialization.json.JsonPrimitive("exec_status"))
            put("state", kotlinx.serialization.json.JsonPrimitive(state))
            put("detail", kotlinx.serialization.json.JsonPrimitive(detail))
            put("model", kotlinx.serialization.json.JsonPrimitive(model))
        }.toString()
        synchronized(early) { lastStatus = json }
        send(json)
    }

    companion object {
        const val EXTRA_PORT = "port"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_MODEL = "model"
        const val EXTRA_SYSTEM = "system"
        private const val RETRY_MS = 500L
    }
}
