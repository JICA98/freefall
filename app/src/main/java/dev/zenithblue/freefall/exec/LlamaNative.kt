package dev.zenithblue.freefall.exec

/**
 * The native engine (app/src/main/cpp). One model per process; every call but [cancel]
 * blocks, so they are made from the executor's own thread. Text crosses as UTF-8 bytes.
 */
internal object LlamaNative {
    external fun init(backendDir: ByteArray)

    external fun pin(cpus: IntArray): Boolean

    external fun load(path: ByteArray, nCtx: Int, nThreads: Int, nBatch: Int): ByteArray

    /** [stable]: byte lengths of beginnings of [prompt] that the next prompts will share. */
    external fun run(prompt: ByteArray, maxTokens: Int, stable: IntArray): ByteArray

    external fun cancel()

    external fun unload()

    external fun describe(): ByteArray
}
