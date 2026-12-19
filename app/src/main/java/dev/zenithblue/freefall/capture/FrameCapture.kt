package dev.zenithblue.freefall.capture

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * One screenshot on demand (spec 03 §9). The MediaProjection and its virtual display are
 * created once per session by [ProjectionService] after the user consents. Between requests the
 * display has no surface, so nothing is rendered or streamed.
 */
object FrameCapture {
    class Frame(val jpegB64: String, val w: Int, val h: Int, val tCaptureNs: Long)

    private val thread by lazy { HandlerThread("ff-capture").apply { start() } }
    private val handler by lazy { Handler(thread.looper) }

    @Volatile
    private var projection: MediaProjection? = null

    @Volatile
    private var display: VirtualDisplay? = null
    private var width = 0
    private var height = 0

    val ready: Boolean get() = display != null

    @Synchronized
    fun attach(p: MediaProjection, d: VirtualDisplay, w: Int, h: Int) {
        projection = p
        display = d
        width = w
        height = h
    }

    @Synchronized
    fun release() {
        try {
            display?.release()
        } catch (e: Exception) {
            // ignore
        }
        try {
            projection?.stop()
        } catch (e: Exception) {
            // ignore
        }
        display = null
        projection = null
    }

    /** Called when the system or the user ends the projection. */
    @Synchronized
    fun onProjectionStopped() {
        try {
            display?.release()
        } catch (e: Exception) {
            // ignore
        }
        display = null
        projection = null
    }

    /** Blocking; call from a worker thread. Returns null when there is no consent or no frame came. */
    @Synchronized
    fun capture(maxSide: Int, timeoutMs: Long = 1500): Frame? {
        val d = display ?: return null
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val latch = CountDownLatch(1)
        reader.setOnImageAvailableListener({ latch.countDown() }, handler)
        try {
            d.surface = reader.surface
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null
            val image = reader.acquireLatestImage() ?: return null
            val tCapture = SystemClock.elapsedRealtimeNanos()
            val bitmap: Bitmap
            try {
                val plane = image.planes[0]
                val rowPixels = plane.rowStride / plane.pixelStride
                val padded = Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888)
                padded.copyPixelsFromBuffer(plane.buffer)
                bitmap = if (rowPixels != width) Bitmap.createBitmap(padded, 0, 0, width, height) else padded
            } finally {
                image.close()
            }
            val scale = maxSide.toFloat() / maxOf(width, height)
            val out = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    bitmap, (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1), true,
                )
            } else {
                bitmap
            }
            val bytes = ByteArrayOutputStream()
            out.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bytes)
            return Frame(Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP), out.width, out.height, tCapture)
        } catch (e: Exception) {
            return null
        } finally {
            try {
                d.surface = null
            } catch (e: Exception) {
                // ignore
            }
            reader.close()
        }
    }

    const val JPEG_QUALITY = 70
}
