package dev.zenithblue.freefall.exec

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The one download of the executor's model that can run at a time, for every screen that
 * shows it (the setup cards, Settings → On-device model). It goes on when its screen is left,
 * can be paused, and continues from the bytes already on the phone when it is started again.
 * [ModelStore.download] does the transfer and the SHA-256 check; this class is the state
 * around it. No Android in here, so it is tested on the JVM.
 *
 * @param fetch the transfer itself; returns when it is over, paused or failed
 * @param post runs a block on the thread the listeners live on (the main thread in the app)
 * @param partBytes how much of an unfinished download is already there
 * @param installed true once the model file is in place
 */
class ModelDownload(
    private val fetch: (url: String, sha256: String, progress: (Long, Long) -> Unit, cancelled: AtomicBoolean) -> ModelStore.Outcome,
    private val post: (() -> Unit) -> Unit,
    private val partBytes: () -> Long,
    private val installed: () -> Boolean,
    private val spawn: (() -> Unit) -> Unit = { work -> thread(name = "ff-model-download", isDaemon = true) { work() } },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    enum class Phase { IDLE, RUNNING, PAUSED, FAILED, DONE }

    /**
     * @param done bytes on the phone so far
     * @param total bytes of the whole file, or the expected size while the server has not said
     * @param message what went wrong, or what was installed; empty while there is nothing to say
     * @param bytesPerSecond over the last few seconds, 0 while unknown
     */
    data class State(val phase: Phase, val done: Long, val total: Long, val message: String = "", val bytesPerSecond: Long = 0) {
        val fraction: Float get() = if (total > 0) (done.toDouble() / total).coerceIn(0.0, 1.0).toFloat() else 0f
    }

    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()
    private val lock = Any()
    private var cancel: AtomicBoolean? = null
    private val rate = RateMeter()

    @Volatile
    var state: State = rest()
        private set

    val running: Boolean get() = state.phase == Phase.RUNNING

    /** The state with nothing running: installed, partly there, or not there. */
    private fun rest(message: String = "", failed: Boolean = false): State {
        if (installed()) return State(Phase.DONE, ModelStore.MODEL_BYTES, ModelStore.MODEL_BYTES, message)
        val have = partBytes()
        val phase = when {
            failed -> Phase.FAILED
            have > 0 -> Phase.PAUSED
            else -> Phase.IDLE
        }
        return State(phase, have, maxOf(ModelStore.MODEL_BYTES, have), message)
    }

    /** Looks at the files again: the model may have been imported or deleted on another screen. */
    fun refresh() {
        synchronized(lock) {
            if (cancel != null) return
            val failed = state.phase == Phase.FAILED
            val now = rest(if (failed || state.phase == Phase.DONE) state.message else "", failed)
            if (now != state) set(now)
        }
    }

    /**
     * Starts, or continues, the download. False when one is running already, or when the model
     * is there and [replace] does not ask for it again.
     */
    fun start(url: String, sha256: String, replace: Boolean = false): Boolean {
        val mine = AtomicBoolean(false)
        synchronized(lock) {
            if (cancel != null || (installed() && !replace)) return false
            cancel = mine
            rate.reset()
            val have = partBytes()
            set(State(Phase.RUNNING, have, maxOf(ModelStore.MODEL_BYTES, have)))
        }
        spawn {
            val outcome = try {
                fetch(url, sha256, { done, total -> onProgress(mine, done, total) }, mine)
            } catch (e: Exception) {
                ModelStore.Outcome(false, "It failed: ${e.javaClass.simpleName}")
            }
            synchronized(lock) {
                if (cancel === mine) cancel = null
                set(
                    when {
                        outcome.ok -> rest(outcome.message)
                        mine.get() -> rest()                       // paused by the user: nothing went wrong
                        else -> rest(outcome.message, failed = true)
                    }
                )
            }
        }
        return true
    }

    /** Stops the transfer; what has arrived stays for the next start. */
    fun pause() {
        synchronized(lock) { cancel?.set(true) }
    }

    fun addListener(l: (State) -> Unit) {
        listeners.addIfAbsent(l)
    }

    fun removeListener(l: (State) -> Unit) {
        listeners.remove(l)
    }

    private fun onProgress(mine: AtomicBoolean, done: Long, total: Long) {
        synchronized(lock) {
            if (cancel !== mine) return
            val speed = rate.add(nowMs(), done)
            set(State(Phase.RUNNING, done, if (total > 0) total else maxOf(ModelStore.MODEL_BYTES, done), bytesPerSecond = speed))
        }
    }

    private fun set(s: State) {
        state = s
        post { for (l in listeners) l(s) }
    }

    /** Bytes per second over the last few seconds, so that one slow moment does not swing the number. */
    class RateMeter(private val windowMs: Long = 6000) {
        private val times = ArrayDeque<Long>()
        private val bytes = ArrayDeque<Long>()

        fun reset() {
            times.clear()
            bytes.clear()
        }

        fun add(nowMs: Long, done: Long): Long {
            times.addLast(nowMs)
            bytes.addLast(done)
            while (times.size > 2 && nowMs - times.first() > windowMs) {
                times.removeFirst()
                bytes.removeFirst()
            }
            val dt = nowMs - times.first()
            val db = done - bytes.first()
            return if (dt >= 500 && db > 0) db * 1000 / dt else 0
        }
    }

    companion object {
        /** Room for the rest of the file and a little more, so the phone is not filled to the last byte. */
        const val SPACE_MARGIN = 64L * 1024 * 1024
        /** Decimal megabytes, as shops and download pages count them: the model is "812 MB". */
        private const val MB = 1_000_000L

        /** Bytes that must be free before a download of [total] is started with [have] already there. */
        fun spaceNeeded(total: Long, have: Long): Long = (total - have).coerceAtLeast(0) + SPACE_MARGIN

        /** "312 of 774 MB · 40 %" */
        fun progressText(done: Long, total: Long): String {
            if (total <= 0) return "${done / MB} MB"
            // The whole is rounded as on the button ("812 MB"); what is there is never rounded up.
            val whole = (total + MB / 2) / MB
            val d = if (done >= total) whole else (done / MB).coerceAtMost(whole)
            return "$d of $whole MB · ${percent(done, total)} %"
        }

        /** Whole percent, and 100 only when every byte is there. */
        fun percent(done: Long, total: Long): Int {
            if (total <= 0) return 0
            if (done >= total) return 100
            return (done * 100 / total).toInt().coerceIn(0, 99)
        }

        /** "about 4 min left", or "" while the speed is not known. */
        fun leftText(done: Long, total: Long, bytesPerSecond: Long): String {
            if (bytesPerSecond <= 0 || total <= done) return ""
            val secs = (total - done) / bytesPerSecond
            return when {
                secs < 60 -> "less than a minute left"
                secs < 3600 -> "about ${(secs + 30) / 60} min left"
                else -> "about ${secs / 3600} h ${(secs % 3600) / 60} min left"
            }
        }

        /** "2.4 MB/s" */
        fun speedText(bytesPerSecond: Long): String {
            if (bytesPerSecond <= 0) return ""
            val tenths = bytesPerSecond * 10 / MB
            return if (tenths >= 10) "${tenths / 10}.${tenths % 10} MB/s" else "${bytesPerSecond / 1000} kB/s"
        }

        /** "812 MB" for the file size shown before a download. */
        fun sizeText(bytes: Long): String = "${(bytes + MB / 2) / MB} MB"
    }
}
