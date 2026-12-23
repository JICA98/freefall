package dev.zenithblue.freefall.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.MenuItem
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.exec.ModelDownload
import dev.zenithblue.freefall.exec.ModelStore
import dev.zenithblue.freefall.ui.Ui.show
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Settings → On-device model (docs/09 §3): the model is not in the APK. It is downloaded
 * from an address set here and checked against a SHA-256, or imported from a file that was
 * pushed to the phone. The download is the same one the setup cards show ([ModelDownloads]):
 * started on either screen, it is seen and paused on both.
 */
class ModelActivity : Activity() {
    private lateinit var settings: Settings
    private lateinit var store: ModelStore
    private lateinit var download: ModelDownload
    private val onDownload: (ModelDownload.State) -> Unit = { s -> showDownload(s) }
    private lateinit var status: TextView
    private lateinit var progress: TextView
    private lateinit var executor: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        title = "On-device model"
        settings = Settings(this)
        store = ModelDownloads.store(this)
        download = ModelDownloads.get(this)
        val page = Ui.page(this)

        Ui.section(page, "Installed").apply { (layoutParams as LinearLayout.LayoutParams).topMargin = 0 }
        status = Ui.body(page, "")
        executor = Ui.caption(page, "")
        progress = Ui.body(page, "")

        Ui.section(page, "Download")
        Ui.caption(page, "The model file ${ModelStore.MODEL_NAME} is about ${ModelDownload.sizeText(ModelStore.MODEL_BYTES)}. It is kept in the app's private storage and only used after its SHA-256 matched. A download that was stopped continues where it was.")
        val url = field(page, "https://… address of the model file", settings.modelUrl)
        val sha = field(page, "SHA-256 of the file (64 hex characters)", settings.modelSha256)
        Ui.button(page, "Download and check") {
            settings.modelUrl = url.text.toString().trim()
            settings.modelSha256 = sha.text.toString().trim()
            when {
                job?.get() == false -> progress.show("An import is running. Stop it first.")
                download.running -> progress.show("The download is already running.")
                else -> {
                    progress.show("Downloading…")
                    download.start(settings.modelUrl, settings.modelSha256, replace = true)
                }
            }
        }
        Ui.button(page, "Stop") {
            download.pause()
            job?.set(true)
        }

        Ui.section(page, "Import a file")
        Ui.caption(page, "For testing: adb push the model to ${ModelStore.TMP_DIR}, then import. The SHA-256 above is checked when one is entered.")
        Ui.button(page, "Import from ${ModelStore.TMP_DIR}") {
            settings.modelSha256 = sha.text.toString().trim()
            run("Importing…") { store.importFrom(File(ModelStore.TMP_DIR), settings.modelSha256) { say(it, -1) } }
        }
        Ui.button(page, "Pick a file") {
            settings.modelSha256 = sha.text.toString().trim()
            try {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_PICK)
            } catch (e: Exception) {
                progress.show("This phone has no file picker.")
            }
        }

        Ui.section(page, "Remove")
        Ui.button(page, "Delete the model") {
            download.pause()
            job?.set(true)
            store.delete()
            download.refresh()
            Harness.instance?.executor?.restart()
            progress.show("Deleted.")
            render()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || uri == null) return
        run("Importing…") { cancel ->
            val stream = contentResolver.openInputStream(uri) ?: return@run ModelStore.Outcome(false, "The file could not be opened.")
            stream.use { store.install(it, settings.modelSha256, { n -> say(n, -1) }, cancel) }
        }
    }

    override fun onResume() {
        super.onResume()
        download.refresh()
        download.addListener(onDownload)
        if (download.running) showDownload(download.state)
        handler.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        download.removeListener(onDownload)
        handler.removeCallbacks(refresh)
    }

    private fun showDownload(s: ModelDownload.State) {
        when (s.phase) {
            ModelDownload.Phase.RUNNING -> progress.show(
                listOf(ModelDownload.progressText(s.done, s.total), ModelDownload.speedText(s.bytesPerSecond)).filter { it.isNotEmpty() }.joinToString(" · ")
            )
            ModelDownload.Phase.PAUSED -> progress.show("Stopped at ${ModelDownload.progressText(s.done, s.total)}. Start again to continue.")
            else -> if (s.message.isNotEmpty()) progress.show(s.message)
        }
        render()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun render() {
        status.show(
            if (store.present()) "${ModelStore.MODEL_NAME}, ${ModelDownload.sizeText(store.modelFile.length())}"
            else "No model is installed.",
        )
        val h = Harness.instance
        executor.show(h?.executor?.line() ?: "Freefall is not running.")
    }

    private fun say(done: Long, total: Long) {
        handler.post { progress.show(ModelDownload.progressText(done, total)) }
    }

    private fun run(label: String, work: (AtomicBoolean) -> ModelStore.Outcome) {
        if (job?.get() == false || download.running) {
            progress.show("Something is already running. Stop it first.")
            return
        }
        val cancel = AtomicBoolean(false)
        job = cancel
        progress.show(label)
        // On its own thread, not tied to this screen: a download goes on when the screen is left.
        thread(name = "ff-model-install", isDaemon = true) {
            val outcome = try {
                work(cancel)
            } catch (e: Exception) {
                ModelStore.Outcome(false, "It failed: ${e.javaClass.simpleName}")
            }
            cancel.set(true)
            handler.post {
                progress.show(outcome.message)
                if (outcome.ok) Harness.instance?.executor?.restart()
                download.refresh()
                render()
            }
        }
    }

    private fun field(page: LinearLayout, hint: String, value: String): EditText {
        val e = EditText(this).apply {
            this.hint = hint
            setText(value)
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
        }
        page.addView(e, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return e
    }

    companion object {
        private const val REQ_PICK = 41

        /** False while an import runs. Shared, so leaving and re-entering the screen does not start a second one. */
        @Volatile
        private var job: AtomicBoolean? = null
    }
}
