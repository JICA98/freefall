package dev.zenithblue.freefall.net

import android.os.SystemClock
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.ui.Settings
import kotlin.concurrent.thread

/**
 * Optional ws://127.0.0.1:8765 with the same protocol (spec 03 §10), for an on-device
 * executor later (M5) and for `adb forward` testing. Off by default. When a token is set
 * in the app, clients must present it.
 */
class LocalServer(private val h: Harness) {
    private var server: MiniWsServer? = null

    @Volatile
    var status: String = "off"
        private set

    val clients: Int get() = server?.connectionCount ?: 0

    @Synchronized
    fun start() {
        if (server != null) return
        val s = MiniWsServer(Settings.LOCAL_PORT, { h.settings.token }, object : MiniWsServer.Listener {
            override fun onOpen(conn: MiniWsServer.Conn) {
                conn.send(h.helloJson())
                val full = h.hub.latestFullJson()
                if (full != null) conn.send(full) else h.router.sendFullState()
                h.timeline.add("net", "local client connected")
            }

            override fun onText(conn: MiniWsServer.Conn, text: String) {
                h.router.onMessage(text, SystemClock.elapsedRealtimeNanos())
            }

            override fun onClose(conn: MiniWsServer.Conn) {
                h.timeline.add("net", "local client gone")
            }
        })
        server = s
        status = "starting"
        // Sockets are opened and closed off the main thread.
        thread(name = "ff-localstart", isDaemon = true) {
            status = try {
                s.start()
                "listening on 127.0.0.1:${Settings.LOCAL_PORT}"
            } catch (e: Exception) {
                "could not start: ${e.javaClass.simpleName}"
            }
        }
    }

    @Synchronized
    fun stop() {
        val s = server ?: return
        server = null
        status = "off"
        thread(name = "ff-localstop", isDaemon = true) { s.stop() }
    }

    fun broadcast(json: String) {
        server?.broadcast(json)
    }
}
