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

    /**
     * How many tokens [text] is for this model, as it would count inside a prompt (the chat
     * template's markers count as one token each, nothing is added at the ends). The prompt's
     * budget is kept with it ([PromptV1]). Same thread as [run].
     */
    fun tokens(text: String): Int

    /** Makes a [run] in flight come back with [ExecResult.ABORTED]. Any thread. */
    fun cancel()
}

/** llama.cpp through JNI. Every call but [cancel] must come from the one thread that loaded it. */
class LlamaEngine private constructor(
    val description: String,
    private val freqs: List<Long?>,
    plan: CpuInfo.Plan,
    pinned: Boolean,
    val loadMs: Long,
) : ExecEngine {

    /** Threads and cores in use now; they follow the cores Android allows this process. */
    @Volatile
    var plan: CpuInfo.Plan = plan
        private set

    @Volatile
    var pinned: Boolean = pinned
        private set

    val threads: Int get() = plan.threads

    /** Called on the model's thread when the allowed cores, and with them the plan, changed. */
    var onCpuChange: ((String) -> Unit)? = null

    /** "2 threads pinned to CPUs 5-6 (allowed 0-3,5-6; big cores 4-7)". */
    fun cpuLine(): String = plan.describe(pinned)

    override fun run(prompt: String, maxTokens: Int, stable: List<String>): ExecResult {
        followAllowedCpus()
        // The native side counts bytes; only a beginning of the prompt can be a mark.
        val marks = stable.filter { it.isNotEmpty() && prompt.startsWith(it) }.map { it.toByteArray(Charsets.UTF_8).size }.toIntArray()
        return ExecResult.parse(LlamaNative.run(prompt.toByteArray(Charsets.UTF_8), maxTokens, marks))
    }

    override fun tokens(text: String): Int {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val n = LlamaNative.tokens(bytes)
        // No model, or a text the tokenizer refused: a token is at least one byte, so the byte
        // count is never too low and the budget stays on the safe side.
        return if (n >= 0) n else bytes.size
    }

    override fun cancel() = LlamaNative.cancel()

    fun unload() = LlamaNative.unload()

    /**
     * Android can move this process to another cpuset at any time (a service starts, the app
     * goes to the back), and that also undoes a pin. So before every step: read what is
     * allowed now, change the thread count when the plan changed, and pin again.
     */
    private fun followAllowedCpus() {
        val now = CpuInfo.plan(freqs, CpuInfo.readAllowed())
        val changed = now != plan
        if (changed && now.threads != plan.threads) LlamaNative.setThreads(now.threads)
        val ok = applyPin(now)
        if (changed || ok != pinned) {
            plan = now
            pinned = ok
            onCpuChange?.invoke(cpuLine())
        }
    }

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
         * thread. Pins that thread to the allowed big cores first, so the model's own threads
         * start there ([CpuInfo.plan]).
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
            val plan = CpuInfo.plan(freqs, CpuInfo.readAllowed())
            val threads = plan.threads
            val pinned = applyPin(plan)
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
            return LlamaEngine(description, freqs, plan, pinned, nowMs() - t0)
        }

        /**
         * Pins the calling thread as [plan] says. A plan without a pin gives the thread back
         * every allowed core, which undoes an earlier pin. True when the thread is pinned now.
         */
        private fun applyPin(plan: CpuInfo.Plan): Boolean {
            if (plan.pin.isNotEmpty()) return LlamaNative.pin(plan.pin.toIntArray())
            plan.allowed?.let { LlamaNative.pin(it.toIntArray()) }
            return false
        }
    }
}
