package dev.zenithblue.freefall.exec

/** One answer of the model, with what it cost. Times are in microseconds, as the engine counts them. */
data class ExecResult(
    val code: Int,
    /** The answer, or what went wrong when [code] is not [OK]. */
    val text: String,
    val promptTokens: Int = 0,
    val cachedTokens: Int = 0,
    val generatedTokens: Int = 0,
    val tokenizeUs: Long = 0,
    val prefillUs: Long = 0,
    val generateUs: Long = 0,
    /** Places in the prompt the engine can go back to afterwards; 0 for models that need none. */
    val checkpoints: Int = 0,
) {
    val ok: Boolean get() = code == OK

    companion object {
        const val OK = 0
        const val NOT_LOADED = 1
        const val TOO_LONG = 2
        const val ABORTED = 3
        const val FAILED = 4

        /**
         * What the native side hands back: one line "code prompt cached generated tokenize_us
         * prefill_us generate_us checkpoints", a newline, then the text. Anything else is a failure.
         */
        fun parse(bytes: ByteArray): ExecResult {
            val nl = bytes.indexOf('\n'.code.toByte())
            if (nl < 0) return ExecResult(FAILED, "the engine's answer has no header")
            val head = String(bytes, 0, nl, Charsets.US_ASCII).trim().split(' ')
            val text = String(bytes, nl + 1, bytes.size - nl - 1, Charsets.UTF_8)
            if (head.size != 8) return ExecResult(FAILED, "the engine's answer has a broken header")
            return try {
                ExecResult(
                    code = head[0].toInt(),
                    text = text,
                    promptTokens = head[1].toInt(),
                    cachedTokens = head[2].toInt(),
                    generatedTokens = head[3].toInt(),
                    tokenizeUs = head[4].toLong(),
                    prefillUs = head[5].toLong(),
                    generateUs = head[6].toLong(),
                    checkpoints = head[7].toInt(),
                )
            } catch (e: NumberFormatException) {
                ExecResult(FAILED, "the engine's answer has a broken header")
            }
        }
    }
}

/** The model as the executor loop sees it. The real one is [LlamaEngine]; tests use a fake. */
interface ExecEngine {
    /**
     * Blocks until the answer is there. Greedy, at most [maxTokens] tokens.
     *
     * @param stable beginnings of [prompt] that the next prompts will share, shortest first.
     *   The executor's model keeps a running state and cannot go back to an arbitrary place
     *   in a prompt; the engine saves that state where these end and goes back to there.
     */
    fun run(prompt: String, maxTokens: Int, stable: List<String> = emptyList()): ExecResult

    /** Makes a [run] in flight come back with [ExecResult.ABORTED]. Any thread. */
    fun cancel()
}

/** llama.cpp through JNI. Every call but [cancel] must come from the one thread that loaded it. */
class LlamaEngine private constructor(val description: String, val threads: Int, val pinned: Boolean, val loadMs: Long) : ExecEngine {

    override fun run(prompt: String, maxTokens: Int, stable: List<String>): ExecResult {
        // The native side counts bytes; only a beginning of the prompt can be a mark.
        val marks = stable.filter { it.isNotEmpty() && prompt.startsWith(it) }.map { it.toByteArray(Charsets.UTF_8).size }.toIntArray()
        return ExecResult.parse(LlamaNative.run(prompt.toByteArray(Charsets.UTF_8), maxTokens, marks))
    }

    override fun cancel() = LlamaNative.cancel()

    fun unload() = LlamaNative.unload()

    companion object {
        const val LIBRARY = "ff_executor"

        /** Room for a 900-token screen, the system text, the goal and the answer, with a margin. */
        const val N_CTX = 2048
        const val N_BATCH = 512

        /** What the native side answers while a model is still loaded (ff_engine.cpp). */
        private const val BUSY = "a model is already loaded"

        class LoadFailed(message: String) : Exception(message)

        /**
         * Loads the library and the model, on the calling thread, which becomes the model's
         * thread. Pins that thread to the big cores first, so the model's own threads start there.
         */
        fun load(path: String, nowMs: () -> Long): LlamaEngine {
            val isArm = (System.getProperty("os.arch") ?: "").let { it.contains("aarch64") || it.contains("arm64") }
            if (isArm && !CpuInfo.hasArm82(CpuInfo.readProcCpuinfo())) {
                throw LoadFailed("this phone's processor is too old for the on-device model (it needs ARMv8.2 with dot product)")
            }
            try {
                System.loadLibrary(LIBRARY)
            } catch (e: UnsatisfiedLinkError) {
                throw LoadFailed("this build has no on-device model library for this phone's processor")
            }
            LlamaNative.init(ByteArray(0))
            val freqs = CpuInfo.readMaxFreqs()
            val big = CpuInfo.bigCores(freqs)
            val threads = CpuInfo.threads(big, freqs.size)
            val pinned = big.isNotEmpty() && LlamaNative.pin(CpuInfo.pinTo(big, freqs, threads).toIntArray())
            val t0 = nowMs()
            var err = ""
            for (attempt in 0 until 20) {
                err = String(LlamaNative.load(path.toByteArray(Charsets.UTF_8), N_CTX, threads, N_BATCH), Charsets.UTF_8)
                // Stopped and started again at once: the model of the last run may still be unloading in this process.
                if (err != BUSY) break
                Thread.sleep(250)
            }
            if (err.isNotEmpty()) throw LoadFailed(err)
            val description = String(LlamaNative.describe(), Charsets.UTF_8)
            return LlamaEngine(description, threads, pinned, nowMs() - t0)
        }
    }
}
