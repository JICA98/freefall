package dev.zenithblue.freefall.ui

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.exec.ExecutorHost
import dev.zenithblue.freefall.exec.ModelDownload
import dev.zenithblue.freefall.exec.ModelStore
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The app's one [ModelDownload], shared by the setup cards and the On-device model screen, so
 * that leaving a screen does not end the download and two screens never start two.
 *
 * It runs in the app's process without a service of its own: it goes on while Freefall is on
 * screen or its accessibility service is on. If Android ends the process in between, the bytes
 * that arrived stay and the next start continues from them.
 */
object ModelDownloads {
    private val main = Handler(Looper.getMainLooper())
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    }

    @Volatile
    private var instance: ModelDownload? = null

    fun store(context: Context): ModelStore = ModelStore(File(context.applicationContext.filesDir, ExecutorHost.MODELS_DIR))

    fun get(context: Context): ModelDownload {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val store = store(context)
            val d = ModelDownload(
                fetch = { url, sha, progress, cancelled -> store.download(client, url, sha, progress, cancelled) },
                post = { block -> main.post { block() } },
                partBytes = { store.partBytes() },
                installed = { store.present() },
            )
            // The executor picks the new model up as soon as it is in place.
            d.addListener { s -> if (s.phase == ModelDownload.Phase.DONE && s.message.isNotEmpty()) Harness.instance?.executor?.restart() }
            instance = d
            return d
        }
    }

    /** True on mobile data and other connections the user may pay for by the megabyte. */
    fun metered(context: Context): Boolean = try {
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered
    } catch (e: Exception) {
        // Without the answer, ask rather than assume Wi-Fi.
        true
    }

    /** True when some network is up at all. */
    fun online(context: Context): Boolean = try {
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetwork != null
    } catch (e: Exception) {
        true
    }

    fun freeBytes(context: Context): Long = try {
        context.applicationContext.filesDir.usableSpace
    } catch (e: Exception) {
        Long.MAX_VALUE
    }
}
