package dev.zenithblue.freefall.net

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.ui.Settings
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

/**
 * The one outgoing WebSocket (spec 03 §10). Connects to the URL from the settings, says
 * `hello`, pushes every state as it is built, and reconnects with a 0.5 → 8 s backoff.
 * This is the only place the app opens a network connection.
 */
class ControllerClient(private val h: Harness) {
    private val main = Handler(Looper.getMainLooper())
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var open = false

    @Volatile
    private var generation = 0
    private var backoffMs = MIN_BACKOFF_MS
    private var url = ""
    private val reconnect = Runnable { openSocket() }

    @Volatile
    var status: String = "not configured"
        private set

    val connected: Boolean get() = open

    /** (Re)connects using the current settings. Safe to call again after a settings change. */
    fun connect() {
        main.post {
            main.removeCallbacks(reconnect)
            closeSocket("settings changed")
            url = h.settings.controllerUrl
            backoffMs = MIN_BACKOFF_MS
            if (!Settings.isValidControllerUrl(url)) {
                status = if (url.isEmpty()) "not configured" else "URL must start with ws:// or wss://"
                return@post
            }
            openSocket()
        }
    }

    fun close() {
        main.post {
            main.removeCallbacks(reconnect)
            closeSocket("service stopped")
            status = "closed"
        }
    }

    fun send(json: String): Boolean {
        if (!open) return false
        return socket?.send(json) ?: false
    }

    private fun closeSocket(reason: String) {
        generation++
        open = false
        socket?.close(1000, reason)
        socket = null
    }

    private fun openSocket() {
        val gen = ++generation
        status = "connecting"
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            status = "bad URL"
            return
        }
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gen != generation) return
                webSocket.send(h.helloJson())
                open = true
                backoffMs = MIN_BACKOFF_MS
                status = "connected"
                h.timeline.add("net", "controller connected")
                h.hub.latestFullJson()?.let { webSocket.send(it) } ?: h.router.sendFullState()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val tRecv = SystemClock.elapsedRealtimeNanos()
                if (gen != generation) return
                h.router.onMessage(text, tRecv)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                lost(gen, "closed")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                lost(gen, t.javaClass.simpleName)
            }
        })
    }

    private fun lost(gen: Int, why: String) {
        main.post {
            if (gen != generation) return@post
            if (open) h.timeline.add("net", "controller lost: $why")
            open = false
            socket = null
            status = "retrying in ${backoffMs} ms ($why)"
            main.removeCallbacks(reconnect)
            main.postDelayed(reconnect, backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    companion object {
        const val MIN_BACKOFF_MS = 500L
        const val MAX_BACKOFF_MS = 8000L
    }
}
