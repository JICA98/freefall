package dev.zenithblue.freefall.net

import android.os.SystemClock
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.ui.Settings
import kotlin.concurrent.thread

/**
 * Optional ws://127.0.0.1:8765 with the same protocol (spec 03 §10), for an on-device
 * on-device executor (docs/09 §3) and for `adb forward` testing. The user's switch is off
 * by default; when a token is set in the app, clients must present it.
 *
 * The on-device executor needs this server too. While it runs, the server is up even with
 * the user's switch off, and then lets in nobody but the executor, which presents a token
 * made for this one run of the app ([executorToken]).
 */
class LocalServer(private val h: Harness) {
    private var server: MiniWsServer? = null

    @Volatile
    var status: String = "off"
        private set

    val clients: Int get() = server?.connectionCount ?: 0

    /** Empty while no on-device executor is wanted. */
    @Volatile
    var executorToken: String = ""

    /** Who may connect, given the token a client presented. */
    internal fun allows(got: String?): Boolean = allows(got, h.settings.localServerEnabled, h.settings.token, executorToken)

    /** Starts or stops the server to match the user's switch and whether an executor wants it. */
    fun sync(sessionOpen: Boolean) {
        if (sessionOpen && (h.settings.localServerEnabled || executorToken.isNotEmpty())) start() else stop()
    }

    @Synchronized
    fun start() {
        if (server != null) return
        val s = MiniWsServer(Settings.LOCAL_PORT, { h.settings.token }, allow = { allows(it) }, listener = object : MiniWsServer.Listener {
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

    companion object {
        /**
         * The executor's token always gets in. Anyone else only while the user's own switch is
         * on, and then with the user's token when one is set.
         */
        fun allows(got: String?, userSwitch: Boolean, userToken: String, executorToken: String): Boolean {
            if (executorToken.isNotEmpty() && got != null && MiniWsServer.sameToken(got, executorToken)) return true
            if (!userSwitch) return false
            return userToken.isEmpty() || (got != null && MiniWsServer.sameToken(got, userToken))
        }
    }
}
