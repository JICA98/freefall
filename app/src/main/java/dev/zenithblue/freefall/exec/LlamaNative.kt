package dev.zenithblue.freefall.exec

/**
 * The native engine (app/src/main/cpp). One model per process; every call but [cancel]
 * blocks, so they are made from the executor's own thread. Text crosses as UTF-8 bytes.
 */
internal object LlamaNative {
    external fun init(backendDir: ByteArray)

    /** Lets the calling thread run on these CPUs only; threads it creates afterwards inherit that. */
    external fun pin(cpus: IntArray): Boolean

    /** Changes the loaded model's thread count; takes effect with the next [run]. */
    external fun setThreads(nThreads: Int)

    external fun load(path: ByteArray, nCtx: Int, nThreads: Int, nBatch: Int): ByteArray

    /** [stable]: byte lengths of beginnings of [prompt] that the next prompts will share. */
    external fun run(prompt: ByteArray, maxTokens: Int, stable: IntArray): ByteArray

    /** Tokens of [text] as inside a prompt (special markers parsed, nothing added); -1 without a model. */
    external fun tokens(text: ByteArray): Int

    external fun cancel()

    external fun unload()

    external fun describe(): ByteArray
}
