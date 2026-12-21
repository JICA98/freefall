package dev.zenithblue.freefall.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.concurrent.thread

/**
 * A minimal RFC 6455 WebSocket server bound to the loopback interface only.
 * Text frames only, no extensions, no TLS. Enough for one or two local executors
 * (M5) and for `adb forward` testing. Uses nothing but the JDK, so it is unit tested
 * on the JVM against OkHttp's client.
 */
class MiniWsServer(
    private val port: Int,
    /** When not empty, clients must pass it as `?token=` or `Authorization: Bearer`. */
    private val token: () -> String,
    private val listener: Listener,
    /**
     * When set, this alone decides who may connect, given the token the client presented
     * (null when it presented none), and [token] is not looked at.
     */
    private val allow: ((String?) -> Boolean)? = null,
) {
    interface Listener {
        fun onOpen(conn: Conn) {}
        fun onText(conn: Conn, text: String) {}
        fun onClose(conn: Conn) {}
    }

    inner class Conn internal constructor(private val socket: Socket, private val out: OutputStream) {
        @Volatile
        var open = true
            private set

        /** Queues a text frame. Never blocks, so it is safe to call from the main thread. */
        fun send(text: String): Boolean {
            if (!open) return false
            val w = writer ?: return false
            return try {
                w.execute { writeFrame(OP_TEXT, text.toByteArray(Charsets.UTF_8)) }
                true
            } catch (e: RejectedExecutionException) {
                false
            }
        }

        internal fun writeFrame(opcode: Int, payload: ByteArray): Boolean {
            if (!open) return false
            return try {
                synchronized(out) {
                    out.write(0x80 or opcode)
                    val n = payload.size
                    when {
                        n < 126 -> out.write(n)
                        n < 65536 -> {
                            out.write(126)
                            out.write(n ushr 8)
                            out.write(n and 0xFF)
                        }
                        else -> {
                            out.write(127)
                            for (shift in 56 downTo 0 step 8) out.write(((n.toLong() ushr shift) and 0xFF).toInt())
                        }
                    }
                    out.write(payload)
                    out.flush()
                }
                true
            } catch (e: Exception) {
                close()
                false
            }
        }

        fun close() {
            if (!open) return
            open = false
            try {
                socket.close()
            } catch (e: Exception) {
                // already closed
            }
        }
    }

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var writer: ExecutorService? = null
    private val conns = CopyOnWriteArraySet<Conn>()

    val running: Boolean get() = server != null

    /** The port actually bound (useful when [port] is 0). */
    val boundPort: Int get() = server?.localPort ?: -1

    val connectionCount: Int get() = conns.size

    @Synchronized
    fun start() {
        if (server != null) return
        val s = ServerSocket(port, 4, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        server = s
        writer = Executors.newSingleThreadExecutor { r -> Thread(r, "ff-localwrite").apply { isDaemon = true } }
        thread(name = "ff-localserver", isDaemon = true) {
            while (!s.isClosed) {
                val socket = try {
                    s.accept()
                } catch (e: Exception) {
                    break
                }
                thread(name = "ff-localconn", isDaemon = true) { serve(socket) }
            }
        }
    }

    @Synchronized
    fun stop() {
        val s = server ?: return
        server = null
        try {
            s.close()
        } catch (e: Exception) {
            // ignore
        }
        for (c in conns) c.close()
        conns.clear()
        writer?.shutdownNow()
        writer = null
    }

    fun broadcast(text: String) {
        for (c in conns) c.send(text)
    }

    private fun serve(socket: Socket) {
        var conn: Conn? = null
        try {
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val out = socket.getOutputStream()
            if (!handshake(input, out)) {
                socket.close()
                return
            }
            conn = Conn(socket, out)
            conns.add(conn)
            listener.onOpen(conn)
            readLoop(conn, input)
        } catch (e: Exception) {
            // connection ended
        } finally {
            try {
                socket.close()
            } catch (e: Exception) {
                // ignore
            }
            if (conn != null) {
                conn.close()
                conns.remove(conn)
                listener.onClose(conn)
            }
        }
    }

    private fun handshake(input: InputStream, out: OutputStream): Boolean {
        val requestLine = readLine(input) ?: return false
        val parts = requestLine.split(' ')
        if (parts.size < 3 || parts[0] != "GET") return reject(out, "400 Bad Request")
        val headers = HashMap<String, String>()
        var total = requestLine.length
        while (true) {
            val line = readLine(input) ?: return false
            if (line.isEmpty()) break
            total += line.length
            if (total > MAX_HEADER_BYTES) return reject(out, "431 Request Header Fields Too Large")
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val key = headers["sec-websocket-key"]
        if (headers["upgrade"]?.lowercase() != "websocket" || key.isNullOrEmpty()) {
            return reject(out, "400 Bad Request")
        }
        // Browsers always send Origin; no web page should be able to drive the phone.
        if (headers.containsKey("origin")) return reject(out, "403 Forbidden")

        val got = queryParam(parts[1], "token")
            ?: headers["authorization"]?.removePrefix("Bearer ")?.trim()
        val rule = allow
        if (rule != null) {
            if (!rule(got)) return reject(out, "401 Unauthorized")
        } else {
            val want = token()
            if (want.isNotEmpty() && (got == null || !sameToken(got, want))) return reject(out, "401 Unauthorized")
        }
        val response = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n"
        out.write(response.toByteArray(Charsets.US_ASCII))
        out.flush()
        return true
    }

    private fun reject(out: OutputStream, status: String): Boolean {
        try {
            out.write("HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
        } catch (e: Exception) {
            // ignore
        }
        return false
    }

    private fun readLoop(conn: Conn, input: InputStream) {
        val message = ByteArrayOutputStream()
        var messageOpcode = 0
        while (conn.open) {
            val b0 = input.read()
            if (b0 < 0) return
            val b1 = readByte(input)
            val fin = b0 and 0x80 != 0
            val opcode = b0 and 0x0F
            val masked = b1 and 0x80 != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = ((readByte(input) shl 8) or readByte(input)).toLong()
            } else if (len == 127L) {
                len = 0
                repeat(8) { len = (len shl 8) or readByte(input).toLong() }
            }
            // Client frames must be masked (RFC 6455 §5.1).
            if (!masked || len < 0 || len > MAX_MESSAGE_BYTES) {
                conn.writeFrame(OP_CLOSE, byteArrayOf(0x03, 0xEA.toByte()))
                return
            }
            val mask = ByteArray(4)
            readFully(input, mask)
            val payload = ByteArray(len.toInt())
            readFully(input, payload)
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()

            when (opcode) {
                OP_CLOSE -> {
                    conn.writeFrame(OP_CLOSE, if (payload.size >= 2) payload.copyOf(2) else ByteArray(0))
                    return
                }
                OP_PING -> conn.writeFrame(OP_PONG, payload)
                OP_PONG -> Unit
                OP_TEXT, OP_BINARY, OP_CONT -> {
                    if (opcode != OP_CONT) {
                        message.reset()
                        messageOpcode = opcode
                    }
                    if (message.size() + payload.size > MAX_MESSAGE_BYTES) {
                        conn.writeFrame(OP_CLOSE, byteArrayOf(0x03, 0xF1.toByte()))
                        return
                    }
                    message.write(payload)
                    if (fin) {
                        if (messageOpcode == OP_TEXT) {
                            listener.onText(conn, String(message.toByteArray(), Charsets.UTF_8))
                        }
                        message.reset()
                    }
                }
                else -> {
                    conn.writeFrame(OP_CLOSE, byteArrayOf(0x03, 0xEA.toByte()))
                    return
                }
            }
        }
    }

    companion object {
        /** Compares without giving away, by timing, how much of a guess was right. */
        fun sameToken(got: String, want: String): Boolean = MessageDigest.isEqual(got.toByteArray(), want.toByteArray())

        const val OP_CONT = 0x0
        const val OP_TEXT = 0x1
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val OP_PING = 0x9
        const val OP_PONG = 0xA
        const val MAX_HEADER_BYTES = 8192
        const val MAX_MESSAGE_BYTES = 1 shl 20
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        fun acceptKey(key: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }

        internal fun queryParam(target: String, name: String): String? {
            val q = target.substringAfter('?', "")
            if (q.isEmpty()) return null
            for (pair in q.split('&')) {
                val i = pair.indexOf('=')
                if (i > 0 && pair.substring(0, i) == name) {
                    return try {
                        URLDecoder.decode(pair.substring(i + 1), "UTF-8")
                    } catch (e: Exception) {
                        null
                    }
                }
            }
            return null
        }

        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return null
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
                if (sb.length > MAX_HEADER_BYTES) return null
            }
            return sb.toString()
        }

        private fun readByte(input: InputStream): Int {
            val b = input.read()
            if (b < 0) throw EOFException()
            return b
        }

        private fun readFully(input: InputStream, buf: ByteArray) {
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) throw EOFException()
                off += n
            }
        }
    }
}
