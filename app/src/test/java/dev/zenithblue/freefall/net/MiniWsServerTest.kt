package dev.zenithblue.freefall.net

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MiniWsServerTest {
    private val client = OkHttpClient()
    private var server: MiniWsServer? = null

    @After
    fun tearDown() {
        server?.stop()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private class Recorder : WebSocketListener() {
        val events = LinkedBlockingQueue<String>()
        override fun onOpen(webSocket: WebSocket, response: Response) { events.add("open") }
        override fun onMessage(webSocket: WebSocket, text: String) { events.add("msg:$text") }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { events.add("fail:${response?.code}") }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { events.add("closed:$code") }
    }

    private fun start(token: String, onText: (MiniWsServer.Conn, String) -> Unit = { c, t -> c.send("echo:$t") }): MiniWsServer {
        val s = MiniWsServer(0, { token }, object : MiniWsServer.Listener {
            override fun onOpen(conn: MiniWsServer.Conn) { conn.send("hello") }
            override fun onText(conn: MiniWsServer.Conn, text: String) = onText(conn, text)
        })
        s.start()
        server = s
        return s
    }

    @Test
    fun acceptKeyMatchesTheRfcExample() {
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", MiniWsServer.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
    }

    @Test
    fun talksToARealWebSocketClient() {
        val s = start("")
        val rec = Recorder()
        val ws = client.newWebSocket(Request.Builder().url("ws://127.0.0.1:${s.boundPort}/").build(), rec)
        assertEquals("open", rec.events.poll(5, TimeUnit.SECONDS))
        assertEquals("msg:hello", rec.events.poll(5, TimeUnit.SECONDS))
        ws.send("""{"v":1,"type":"get_state"}""")
        assertEquals("""msg:echo:{"v":1,"type":"get_state"}""", rec.events.poll(5, TimeUnit.SECONDS))

        // A message larger than 64 KB exercises the 64-bit length form in both directions.
        val big = "x".repeat(70_000) + "é✓"
        ws.send(big)
        assertEquals("msg:echo:$big", rec.events.poll(5, TimeUnit.SECONDS))

        // A mid-sized one uses the 16-bit length form.
        val mid = "y".repeat(300)
        s.broadcast(mid)
        assertEquals("msg:$mid", rec.events.poll(5, TimeUnit.SECONDS))
        assertEquals(1, s.connectionCount)

        ws.close(1000, "bye")
        assertEquals("closed:1000", rec.events.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun tokenIsRequiredWhenSet() {
        val s = start("s3cret")
        val bad = Recorder()
        client.newWebSocket(Request.Builder().url("ws://127.0.0.1:${s.boundPort}/").build(), bad)
        assertEquals("fail:401", bad.events.poll(5, TimeUnit.SECONDS))

        val wrong = Recorder()
        client.newWebSocket(Request.Builder().url("ws://127.0.0.1:${s.boundPort}/?token=nope").build(), wrong)
        assertEquals("fail:401", wrong.events.poll(5, TimeUnit.SECONDS))

        val query = Recorder()
        client.newWebSocket(Request.Builder().url("ws://127.0.0.1:${s.boundPort}/?token=s3cret").build(), query)
        assertEquals("open", query.events.poll(5, TimeUnit.SECONDS))

        val header = Recorder()
        client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:${s.boundPort}/").header("Authorization", "Bearer s3cret").build(), header,
        )
        assertEquals("open", header.events.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun requestsFromWebPagesAreRefused() {
        val s = start("")
        val rec = Recorder()
        client.newWebSocket(
            Request.Builder().url("ws://127.0.0.1:${s.boundPort}/").header("Origin", "https://evil.example").build(), rec,
        )
        assertEquals("fail:403", rec.events.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun stopClosesClientsAndFreesThePort() {
        val s = start("")
        val rec = Recorder()
        client.newWebSocket(Request.Builder().url("ws://127.0.0.1:${s.boundPort}/").build(), rec)
        assertEquals("open", rec.events.poll(5, TimeUnit.SECONDS))
        assertEquals("msg:hello", rec.events.poll(5, TimeUnit.SECONDS))
        assertTrue(s.running)
        s.stop()
        val end = rec.events.poll(5, TimeUnit.SECONDS)
        assertNotNull(end)
        assertTrue(end!!.startsWith("fail") || end.startsWith("closed"))
        assertTrue(!s.running)
        assertNull(MiniWsServer.queryParam("/", "token"))
        assertEquals("a b", MiniWsServer.queryParam("/x?y=1&token=a%20b", "token"))
    }
}
