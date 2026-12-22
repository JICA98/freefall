package dev.zenithblue.freefall.exec

import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** The download the setup cards show: start, progress, pause, resume, failure, and its words. */
class ModelDownloadTest {
    private lateinit var root: File
    private lateinit var store: ModelStore
    private var server: ServerSocket? = null

    /** A stand-in "model": the GGUF magic and some bytes. */
    private val model = "GGUF".toByteArray() + ByteArray(400_000) { (it * 31 % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(model).joinToString("") { "%02x".format(it) }

    @Before
    fun setUp() {
        root = Files.createTempDirectory("ff-download").toFile()
        store = ModelStore(File(root, "models"))
    }

    @After
    fun tearDown() {
        server?.close()
        root.deleteRecursively()
    }

    /** A download whose transfer is a script: the test decides what arrives and how it ends. */
    private class Scripted {
        var part = 0L
        var installed = false
        val states = ArrayList<ModelDownload.State>()
        var work: (() -> Unit)? = null
        var clock = 0L
        var fetch: (progress: (Long, Long) -> Unit, cancelled: AtomicBoolean) -> ModelStore.Outcome = { _, _ -> ModelStore.Outcome(true, "Model installed.") }
        val download = ModelDownload(
            fetch = { _, _, progress, cancelled -> fetch(progress, cancelled) },
            post = { it() },
            partBytes = { part },
            installed = { installed },
            spawn = { work = it },
            nowMs = { clock },
        ).also { d -> d.addListener { states.add(it) } }

        fun finish() {
            val w = work
            work = null
            w?.invoke()
        }
    }

    @Test
    fun aDownloadRunsReportsAndEndsInstalled() {
        val s = Scripted()
        assertEquals(ModelDownload.Phase.IDLE, s.download.state.phase)
        s.fetch = { progress, _ ->
            s.clock = 1000
            progress(100_000_000, 800_000_000)
            s.clock = 2000
            progress(300_000_000, 800_000_000)
            s.installed = true
            ModelStore.Outcome(true, "Model installed.")
        }
        assertTrue(s.download.start("https://example.invalid/m.gguf", sha))
        assertTrue(s.download.running)
        // A second start while one runs does nothing.
        assertFalse(s.download.start("https://example.invalid/m.gguf", sha))
        s.finish()
        val phases = s.states.map { it.phase }
        assertEquals(listOf(ModelDownload.Phase.RUNNING, ModelDownload.Phase.RUNNING, ModelDownload.Phase.RUNNING, ModelDownload.Phase.DONE), phases)
        assertEquals(300_000_000L, s.states[2].done)
        assertEquals(800_000_000L, s.states[2].total)
        assertEquals(200_000_000L, s.states[2].bytesPerSecond)
        assertEquals("Model installed.", s.download.state.message)
        assertEquals(1f, s.download.state.fraction, 0f)
        // The model is there: nothing more to start.
        assertFalse(s.download.start("https://example.invalid/m.gguf", sha))
        // Unless it is asked for again on purpose (the developer screen does that).
        assertTrue(s.download.start("https://example.invalid/m.gguf", sha, replace = true))
    }

    @Test
    fun aPauseIsNotAFailureAndKeepsWhatArrived() {
        val s = Scripted()
        s.fetch = { progress, cancelled ->
            progress(200_000_000, 800_000_000)
            s.part = 200_000_000
            // The transfer notices the pause and stops, as ModelStore.download does.
            assertTrue(cancelled.get())
            ModelStore.Outcome(false, "Stopped. Start again to continue.")
        }
        s.download.start("u", sha)
        s.download.pause()
        s.finish()
        val end = s.download.state
        assertEquals(ModelDownload.Phase.PAUSED, end.phase)
        assertEquals("", end.message)
        assertEquals(200_000_000L, end.done)
        assertEquals(ModelStore.MODEL_BYTES, end.total)
        // The next start continues from there.
        s.fetch = { _, _ ->
            s.installed = true
            ModelStore.Outcome(true, "Model installed.")
        }
        assertTrue(s.download.start("u", sha))
        assertEquals(200_000_000L, s.download.state.done)
        s.finish()
        assertEquals(ModelDownload.Phase.DONE, s.download.state.phase)
    }

    @Test
    fun aFailureSaysWhatHappenedAndCanBeTriedAgain() {
        val s = Scripted()
        s.fetch = { _, _ -> ModelStore.Outcome(false, "The server answered 503.") }
        s.download.start("u", sha)
        s.finish()
        assertEquals(ModelDownload.Phase.FAILED, s.download.state.phase)
        assertEquals("The server answered 503.", s.download.state.message)
        // Looking at the files again does not wipe the reason off the card.
        s.download.refresh()
        assertEquals("The server answered 503.", s.download.state.message)
        s.fetch = { _, _ -> throw IllegalStateException("boom") }
        assertTrue(s.download.start("u", sha))
        s.finish()
        assertEquals(ModelDownload.Phase.FAILED, s.download.state.phase)
        assertEquals("It failed: IllegalStateException", s.download.state.message)
    }

    @Test
    fun refreshSeesAModelThatCameOrWentOnAnotherScreen() {
        val s = Scripted()
        s.installed = true
        s.download.refresh()
        assertEquals(ModelDownload.Phase.DONE, s.download.state.phase)
        s.installed = false
        s.part = 5_000_000
        s.download.refresh()
        assertEquals(ModelDownload.Phase.PAUSED, s.download.state.phase)
        s.part = 0
        s.download.refresh()
        assertEquals(ModelDownload.Phase.IDLE, s.download.state.phase)
        val before = s.states.size
        // Nothing changed: nobody is told.
        s.download.refresh()
        assertEquals(before, s.states.size)
    }

    @Test
    fun overARealConnectionItPausesAndContinuesToACheckedFile() {
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        val url = serve(holdAfter = 150_000, entered = entered, go = go)
        val ended = CountDownLatch(1)
        val d = ModelDownload(
            fetch = { u, h, progress, cancelled -> store.download(OkHttpClient(), u, h, progress, cancelled) },
            post = { it() },
            partBytes = { store.partBytes() },
            installed = { store.present() },
        )
        d.addListener { if (it.phase != ModelDownload.Phase.RUNNING) ended.countDown() }
        assertTrue(d.start(url, sha))
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        // Pause once some of the file is on disk, not before the first byte was written.
        val until = System.nanoTime() + 10_000_000_000L
        while (store.partBytes() == 0L && System.nanoTime() < until) Thread.sleep(10)
        assertTrue(store.partBytes() > 0)
        d.pause()
        go.countDown()
        assertTrue(ended.await(10, TimeUnit.SECONDS))
        assertEquals(ModelDownload.Phase.PAUSED, d.state.phase)
        assertTrue(d.state.done in 1 until model.size.toLong())
        assertFalse(store.present())

        val done = CountDownLatch(1)
        d.addListener { if (it.phase == ModelDownload.Phase.DONE) done.countDown() }
        assertTrue(d.start(url, sha))
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertTrue(store.present())
        assertEquals(model.size.toLong(), store.modelFile.length())
        assertEquals(0L, store.partBytes())
    }

    @Test
    fun theWordsOnTheCard() {
        assertEquals("812 MB", ModelDownload.sizeText(ModelStore.MODEL_BYTES))
        assertEquals("312 of 812 MB · 38 %", ModelDownload.progressText(312_400_000, 811_841_152))
        assertEquals("5 MB", ModelDownload.progressText(5_000_000, -1))
        assertEquals("811 of 812 MB · 99 %", ModelDownload.progressText(811_841_151, 811_841_152))
        assertEquals("812 of 812 MB · 100 %", ModelDownload.progressText(811_841_152, 811_841_152))
        // 100 % only when every byte is there.
        assertEquals(99, ModelDownload.percent(811_841_151, 811_841_152))
        assertEquals(100, ModelDownload.percent(811_841_152, 811_841_152))
        assertEquals(0, ModelDownload.percent(10, 0))
        assertEquals("2.4 MB/s", ModelDownload.speedText(2_400_000))
        assertEquals("350 kB/s", ModelDownload.speedText(350_000))
        assertEquals("", ModelDownload.speedText(0))
        assertEquals("", ModelDownload.leftText(100, 1000, 0))
        assertEquals("less than a minute left", ModelDownload.leftText(700_000_000, 811_841_152, 5_000_000))
        assertEquals("about 4 min left", ModelDownload.leftText(100_000_000, 811_841_152, 3_000_000))
        assertEquals("about 2 h 15 min left", ModelDownload.leftText(0, 811_841_152, 100_000))
        assertEquals("", ModelDownload.leftText(811_841_152, 811_841_152, 100_000))
    }

    @Test
    fun theRoomADownloadNeeds() {
        assertEquals(ModelStore.MODEL_BYTES + ModelDownload.SPACE_MARGIN, ModelDownload.spaceNeeded(ModelStore.MODEL_BYTES, 0))
        assertEquals(11_841_152L + ModelDownload.SPACE_MARGIN, ModelDownload.spaceNeeded(ModelStore.MODEL_BYTES, 800_000_000))
        assertEquals(ModelDownload.SPACE_MARGIN, ModelDownload.spaceNeeded(100, 500))
    }

    @Test
    fun theSpeedIsTakenOverTheLastSeconds() {
        val m = ModelDownload.RateMeter(windowMs = 4000)
        assertEquals(0L, m.add(0, 0))
        // Too soon to say.
        assertEquals(0L, m.add(200, 1_000_000))
        assertEquals(2_000_000L, m.add(1000, 2_000_000))
        // A stall: the number sinks instead of freezing at the old speed.
        assertEquals(1_000_000L, m.add(2000, 2_000_000))
        assertTrue(m.add(9000, 2_000_000) == 0L)
        m.reset()
        assertEquals(0L, m.add(10_000, 5_000_000))
    }

    /** A tiny HTTP server with Range support. It sends [holdAfter] bytes, then waits for [go]. */
    private fun serve(holdAfter: Int, entered: CountDownLatch, go: CountDownLatch): String {
        val s = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        server = s
        var first = true
        thread(isDaemon = true) {
            while (!s.isClosed) {
                val c = try {
                    s.accept()
                } catch (e: Exception) {
                    break
                }
                thread(isDaemon = true) {
                    try {
                        c.use { socket ->
                            val input = socket.getInputStream().bufferedReader()
                            var from = 0
                            while (true) {
                                val line = input.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.lowercase().startsWith("range: bytes=")) from = line.substringAfter("=").substringBefore("-").trim().toInt()
                            }
                            val out = socket.getOutputStream()
                            val body = model.copyOfRange(from.coerceIn(0, model.size), model.size)
                            val head = if (from > 0) "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $from-${model.size - 1}/${model.size}\r\n" else "HTTP/1.1 200 OK\r\n"
                            out.write((head + "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                            val hold = synchronized(this) {
                                val h = first
                                first = false
                                h
                            }
                            if (hold) {
                                out.write(body, 0, holdAfter)
                                out.flush()
                                entered.countDown()
                                go.await(10, TimeUnit.SECONDS)
                                Thread.sleep(150)
                                out.write(body, holdAfter, body.size - holdAfter)
                            } else {
                                out.write(body)
                            }
                            out.flush()
                        }
                    } catch (e: Exception) {
                        // The client went away: that is the pause.
                    }
                }
            }
        }
        return "http://127.0.0.1:${s.localPort}/model.gguf"
    }
}
