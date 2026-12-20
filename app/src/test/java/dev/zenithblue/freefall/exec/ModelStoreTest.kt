package dev.zenithblue.freefall.exec

import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Installing the model file: hash check, GGUF check, download with resume, import. */
class ModelStoreTest {
    private lateinit var root: File
    private lateinit var store: ModelStore
    private var server: ServerSocket? = null

    /** A stand-in "model": the GGUF magic and some bytes. */
    private val model = "GGUF".toByteArray() + ByteArray(300_000) { (it * 31 % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(model).joinToString("") { "%02x".format(it) }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("ff-models").toFile()
        store = ModelStore(File(root, "models"))
    }

    @After
    fun tearDown() {
        server?.close()
        root.deleteRecursively()
    }

    /**
     * A few lines of HTTP on a socket, serving [model] at any path and honouring Range.
     * [cutAfter] > 0 breaks the first answer after that many bytes.
     */
    private fun serve(cutAfter: Int = 0, status: Int = 200, ranges: MutableList<String> = ArrayList()): String {
        val s = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        server = s
        var first = true
        thread(isDaemon = true) {
            while (!s.isClosed) {
                val c = try {
                    s.accept()
                } catch (e: Exception) {
                    break
                }
                try {
                    val reader = c.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    var range: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
                    }
                    ranges.add(range ?: "")
                    val out = c.getOutputStream()
                    fun head(code: String, length: Int) =
                        out.write("HTTP/1.1 $code\r\nContent-Length: $length\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    val from = range?.removePrefix("bytes=")?.substringBefore("-")?.toIntOrNull() ?: 0
                    when {
                        status != 200 -> head("$status Nope", 0)
                        from >= model.size -> head("416 Range Not Satisfiable", 0)
                        else -> {
                            val body = model.copyOfRange(from, model.size)
                            head(if (range != null) "206 Partial Content" else "200 OK", body.size)
                            if (first && cutAfter > 0) {
                                first = false
                                out.write(body, 0, cutAfter)   // fewer bytes than promised: a broken download
                            } else {
                                out.write(body)
                            }
                        }
                    }
                    out.flush()
                } catch (e: Exception) {
                    // the client went away
                } finally {
                    c.close()
                }
            }
        }
        return "http://127.0.0.1:${s.localPort}/m.gguf"
    }

    @Test
    fun aFileWithTheRightHashIsInstalled() {
        assertFalse(store.present())
        val seen = ArrayList<Long>()
        val out = store.install(model.inputStream(), sha.uppercase(), { seen.add(it) })
        assertTrue(out.message, out.ok)
        assertEquals(sha, out.sha256)
        assertEquals(model.size.toLong(), out.bytes)
        assertTrue(store.present())
        assertTrue(store.modelFile.readBytes().contentEquals(model))
        assertEquals(model.size.toLong(), seen.last())
    }

    @Test
    fun aWrongHashKeepsTheModelThatWasThere() {
        assertTrue(store.install(model.inputStream(), sha).ok)
        val other = "GGUF".toByteArray() + ByteArray(5000) { 7 }
        val out = store.install(other.inputStream(), sha)
        assertFalse(out.ok)
        assertTrue(out.message.contains("not the expected one"))
        assertTrue(store.modelFile.readBytes().contentEquals(model))
        assertFalse(File(root, "models/${ModelStore.MODEL_NAME}.part").exists())
    }

    @Test
    fun withoutAHashAnImportIsTakenAndTheHashReported() {
        val out = store.install(model.inputStream(), "")
        assertTrue(out.ok)
        assertTrue(out.message.contains(sha))
        assertTrue(out.message.contains("not checked"))
    }

    @Test
    fun somethingThatIsNotAModelIsRefused() {
        val page = "<html>Sign in to download</html>".toByteArray() + ByteArray(4000)
        val out = store.install(page.inputStream(), "")
        assertFalse(out.ok)
        assertTrue(out.message.contains("not a GGUF"))
        assertFalse(store.present())
        assertFalse(store.install(model.inputStream(), "abc").ok)   // a hash that is not a hash
    }

    @Test
    fun aDownloadNeedsAHashAndAnHttpAddress() {
        val client = OkHttpClient()
        assertFalse(store.download(client, serve(), "").ok)
        assertFalse(store.download(client, "ftp://example.org/m.gguf", sha).ok)
        assertFalse(store.present())
    }

    @Test
    fun aDownloadIsCheckedAndInstalled() {
        val progress = ArrayList<Pair<Long, Long>>()
        val out = store.download(OkHttpClient(), serve(), sha, { d, t -> progress.add(d to t) })
        assertTrue(out.message, out.ok)
        assertTrue(store.modelFile.readBytes().contentEquals(model))
        assertEquals(model.size.toLong() to model.size.toLong(), progress.last())
    }

    @Test
    fun aDownloadWithTheWrongHashIsDeleted() {
        val out = store.download(OkHttpClient(), serve(), "0".repeat(64))
        assertFalse(out.ok)
        assertFalse(store.present())
    }

    @Test
    fun aBrokenDownloadContinuesWhereItStopped() {
        val ranges = ArrayList<String>()
        val url = serve(cutAfter = 100_000, ranges = ranges)
        val client = OkHttpClient()
        val first = store.download(client, url, sha)
        assertFalse(first.ok)
        assertTrue(first.message.contains("Start it again"))
        assertFalse(store.present())

        val second = store.download(client, url, sha)
        assertTrue(second.message, second.ok)
        assertTrue(store.modelFile.readBytes().contentEquals(model))
        assertEquals("", ranges[0])
        assertTrue("the second request should ask for the rest, it asked for '${ranges[1]}'", ranges[1].startsWith("bytes=") && ranges[1] != "bytes=0-")
    }

    @Test
    fun aServerErrorIsReported() {
        val out = store.download(OkHttpClient(), serve(status = 404), sha)
        assertFalse(out.ok)
        assertTrue(out.message.contains("404"))
    }

    @Test
    fun aDownloadCanBeStopped() {
        val out = store.download(OkHttpClient(), serve(), sha, cancelled = AtomicBoolean(true))
        assertFalse(out.ok)
        assertFalse(store.present())
    }

    @Test
    fun importTakesTheModelAndTheSystemTextFromAFolder() {
        val tmp = File(root, "tmp").apply { mkdirs() }
        File(tmp, ModelStore.MODEL_NAME).writeBytes(model)
        File(tmp, ModelStore.SYSTEM_NAME).writeText("You are the executor.\n")
        val out = store.importFrom(tmp, sha)
        assertTrue(out.message, out.ok)
        assertTrue(out.message.contains("system text"))
        assertTrue(store.present())
        assertEquals("You are the executor.", store.systemText(null))
    }

    @Test
    fun anImportThatCannotReadTheFolderSaysHowToCopyTheFileIn() {
        val out = store.importFrom(File(root, "nothing-here"), "")
        assertFalse(out.ok)
        assertTrue(out.message.contains("run-as"))
    }

    @Test
    fun theShippedSystemTextWinsOverAnImportedOne() {
        assertNull(store.systemText(null))
        assertNull(store.systemText("  \n"))
        File(root, "models").mkdirs()
        store.systemFile.writeText("imported")
        assertEquals("imported", store.systemText(null))
        assertEquals("shipped", store.systemText("shipped\n"))
    }

    @Test
    fun deleteRemovesTheModel() {
        assertTrue(store.install(model.inputStream(), sha).ok)
        store.delete()
        assertFalse(store.present())
    }
}
