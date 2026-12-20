package dev.zenithblue.freefall.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import dev.zenithblue.freefall.R

/**
 * Foreground service that holds the MediaProjection for this session. Android 10+ only
 * allows screen capture from a foreground service of type mediaProjection.
 */
class ProjectionService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            FrameCapture.release()
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        startAsForeground()
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, data)
            if (projection == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    FrameCapture.onProjectionStopped()
                    stopSelf()
                }
            }, Handler(Looper.getMainLooper()))

            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            dm.getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
            // Capture at no more than MAX_SIDE on the long side; requests scale down from there.
            val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(metrics.widthPixels, metrics.heightPixels))
            val w = (metrics.widthPixels * scale).toInt().coerceAtLeast(2) and 1.inv()
            val h = (metrics.heightPixels * scale).toInt().coerceAtLeast(2) and 1.inv()
            val display = projection.createVirtualDisplay(
                "freefall-frame", w, h, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, null,
            )
            if (display == null) {
                projection.stop()
                stopSelf()
                return START_NOT_STICKY
            }
            FrameCapture.attach(projection, display, w, h)
        } catch (e: Exception) {
            FrameCapture.release()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        FrameCapture.release()
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.capture_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val notification: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.capture_title))
            .setContentText(getString(R.string.capture_text))
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "dev.zenithblue.freefall.STOP_CAPTURE"
        private const val CHANNEL = "capture"
        private const val NOTIFICATION_ID = 7
        private const val MAX_SIDE = 1344

        fun start(context: Context, resultCode: Int, data: Intent) {
            val i = Intent(context, ProjectionService::class.java)
                .putExtra(EXTRA_CODE, resultCode)
                .putExtra(EXTRA_DATA, data)
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ProjectionService::class.java))
        }
    }
}
