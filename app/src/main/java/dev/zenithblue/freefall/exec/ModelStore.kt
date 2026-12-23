package dev.zenithblue.freefall.exec

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where the executor's model lives (docs/09 §3): outside the APK, in app-private files. It
 * gets there by a download whose SHA-256 is checked, or by importing a file that was pushed
 * to the phone. Plain java.io, so it is tested on the JVM.
 *
 * @param dir `files/models` of the app
 */
class ModelStore(private val dir: File) {
    data class Outcome(val ok: Boolean, val message: String, val sha256: String = "", val bytes: Long = 0)

    val modelFile = File(dir, MODEL_NAME)
    private val partFile = File(dir, "$MODEL_NAME.part")

    fun present(): Boolean = modelFile.isFile && modelFile.length() > MIN_BYTES

    /** How much of an unfinished download is already on the phone; a new download continues from there. */
    fun partBytes(): Long = if (partFile.isFile) partFile.length() else 0L

    /**
     * Copies [source] in as the model. With [expectedSha256] the copy is thrown away unless
     * its hash matches; without one the hash is only reported. The file that was there before
     * stays until the new one is complete and checked.
     */
    fun install(source: InputStream, expectedSha256: String, progress: (Long) -> Unit = {}, cancelled: AtomicBoolean = AtomicBoolean(false)): Outcome {
        dir.mkdirs()
        partFile.delete()
        return finish(append(source, MessageDigest.getInstance("SHA-256"), 0, progress, cancelled), expectedSha256)
    }

    /**
     * Downloads the model. A SHA-256 is required: a model that came over the network is not
     * used unchecked. A download that was cut off continues where it stopped when the server
     * allows it.
     */
    fun download(
        client: OkHttpClient,
        url: String,
        expectedSha256: String,
        progress: (done: Long, total: Long) -> Unit = { _, _ -> },
        cancelled: AtomicBoolean = AtomicBoolean(false),
    ): Outcome {
        val want = normalizeSha(expectedSha256) ?: return Outcome(false, "Enter the file's SHA-256 (64 hex characters) first. A downloaded model is not used unchecked.")
        if (!(url.startsWith("https://") || url.startsWith("http://"))) return Outcome(false, "The address must start with https:// or http://")
        dir.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        var have = if (partFile.isFile) partFile.length() else 0L
        return try {
            val request = Request.Builder().url(url).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 206 && have > 0 -> hashFile(partFile, digest)   // the server continues: count what is there
                    response.code == 416 && have > 0 -> {                               // nothing left to send: check what is there
                        hashFile(partFile, digest)
                        return finish(Part(have, digest, null), want)
                    }
                    response.isSuccessful -> {
                        partFile.delete()
                        have = 0
                    }
                    else -> return Outcome(false, "The server answered ${response.code}.")
                }
                val body = response.body ?: return Outcome(false, "The server sent nothing.")
                val total = if (body.contentLength() > 0) have + body.contentLength() else -1L
                finish(append(body.byteStream(), digest, have, { progress(it, total) }, cancelled), want)
            }
        } catch (e: Exception) {
            Outcome(false, "The download stopped: ${e.javaClass.simpleName}${e.message?.let { ": $it" } ?: ""}. Start it again to continue.")
        }
    }

    /**
     * Takes the model from a folder such as `/data/local/tmp` (docs/09 §3). Recent Android
     * versions do not let an app read that folder; the message then says how to copy the file
     * in with adb instead.
     */
    fun importFrom(folder: File, expectedSha256: String, progress: (Long) -> Unit = {}): Outcome {
        val source = File(folder, MODEL_NAME)
        if (!source.exists() || !source.canRead()) {
            return Outcome(false, "Android does not let this app read ${source.path}. $RUN_AS_HINT")
        }
        return try {
            source.inputStream().use { install(it, expectedSha256, progress) }
        } catch (e: Exception) {
            Outcome(false, "Android does not let this app read ${source.path}. $RUN_AS_HINT")
        }
    }

    fun delete() {
        modelFile.delete()
        partFile.delete()
        removeOlder()
    }

    /**
     * Model files of earlier versions (and their unfinished downloads) that are still in the
     * folder: 812 MB each that nothing reads any more. Removed once the current model is in
     * place, and with [delete].
     */
    fun olderFiles(): List<File> = dir.listFiles()?.filter {
        it.isFile && it != modelFile && it != partFile && (it.name.endsWith(".gguf") || it.name.endsWith(".gguf.part"))
    }?.sortedBy { it.name } ?: emptyList()

    private fun removeOlder() {
        for (f in olderFiles()) f.delete()
    }

    private class Part(val bytes: Long, val digest: MessageDigest, val error: String?)

    private fun append(source: InputStream, digest: MessageDigest, start: Long, progress: (Long) -> Unit, cancelled: AtomicBoolean): Part {
        var done = start
        RandomAccessFile(partFile, "rw").use { out ->
            out.seek(start)
            out.setLength(start)
            val buf = ByteArray(1 shl 16)
            var lastReport = 0L
            while (true) {
                if (cancelled.get()) return Part(done, digest, "Stopped. Start again to continue.")
                val n = source.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                digest.update(buf, 0, n)
                done += n
                if (done - lastReport >= REPORT_EVERY) {
                    lastReport = done
                    progress(done)
                }
            }
        }
        progress(done)
        return Part(done, digest, null)
    }

    private fun finish(part: Part, expectedSha256: String): Outcome {
        if (part.error != null) return Outcome(false, part.error, bytes = part.bytes)
        val sha = part.digest.digest().joinToString("") { "%02x".format(it) }
        val want = normalizeSha(expectedSha256)
        if (expectedSha256.isNotBlank() && want == null) {
            partFile.delete()
            return Outcome(false, "The SHA-256 to check against is not 64 hex characters.", sha, part.bytes)
        }
        if (want != null && want != sha) {
            partFile.delete()
            return Outcome(false, "The file's SHA-256 is $sha, not the expected one. It was deleted.", sha, part.bytes)
        }
        if (!isGguf(partFile)) {
            partFile.delete()
            return Outcome(false, "That is not a GGUF model file. It was deleted.", sha, part.bytes)
        }
        modelFile.delete()
        if (!partFile.renameTo(modelFile)) return Outcome(false, "The file could not be moved into place.", sha, part.bytes)
        removeOlder()
        val checked = if (want != null) "SHA-256 matches" else "SHA-256 $sha (not checked against anything)"
        return Outcome(true, "Model installed: ${part.bytes / (1024 * 1024)} MB, $checked.", sha, part.bytes)
    }

    companion object {
        /**
         * The executor model: v5, `jica98/ff-exec-q35-08b-v5` on Hugging Face, the Q8_0 GGUF at the
         * repository's root (before it v2 of docs/11 and v1 of docs/10). It reads the prompt of docs/10.
         */
        const val MODEL_NAME = "ff-exec-q35-08b-v5-Q8_0.gguf"
        const val MODEL_URL = "https://huggingface.co/jica98/ff-exec-q35-08b-v5/resolve/main/ff-exec-q35-08b-v5-Q8_0.gguf"
        const val MODEL_SHA256 = "3bab52f65256cc21fae2dc1bd4dcb5cd3becef310bb0d6a46c68b40b66d3c16e"
        const val MODEL_BYTES = 811_841_152L
        const val TMP_DIR = "/data/local/tmp"
        const val RUN_AS_HINT =
            "With a debug build, copy it in from a computer instead: adb shell run-as dev.zenithblue.freefall mkdir -p files/models, then " +
                "adb shell run-as dev.zenithblue.freefall cp $TMP_DIR/$MODEL_NAME files/models/. Or put the file in Downloads and use Pick a file."

        /** Smaller than any real model, larger than an error page saved by mistake. */
        const val MIN_BYTES = 1024L
        private const val REPORT_EVERY = 1L * 1024 * 1024

        fun normalizeSha(s: String): String? = s.trim().lowercase().takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

        fun isGguf(file: File): Boolean = try {
            file.inputStream().use { s ->
                val magic = ByteArray(4)
                s.read(magic) == 4 && String(magic, Charsets.US_ASCII) == "GGUF"
            }
        } catch (e: Exception) {
            false
        }

        private fun hashFile(file: File, digest: MessageDigest) {
            file.inputStream().use { s ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = s.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
        }
    }
}
