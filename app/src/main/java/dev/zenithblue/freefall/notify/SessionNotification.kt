package dev.zenithblue.freefall.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.R
import dev.zenithblue.freefall.arbiter.AgentState
import dev.zenithblue.freefall.ui.HomeActivity

/**
 * The persistent notification of an open session (docs/08 §7): the bar's status line, and the
 * actions Stop (ends the task) and Close (ends the session). It is an ordinary ongoing
 * notification posted by the accessibility service; without the notification permission it
 * simply does not show, and everything else works.
 */
class SessionNotification(private val context: Context) {
    private val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var channelMade = false

    fun show(statusLine: String, agent: AgentState) {
        try {
            if (!channelMade) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, context.getString(R.string.session_channel), NotificationManager.IMPORTANCE_LOW)
                        .apply { setShowBadge(false) }
                )
                channelMade = true
            }
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val b = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_freefall)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(statusLine)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(open)
            if (agent != AgentState.STOPPED) {
                b.addAction(action(R.string.notif_stop, ACTION_STOP, 1))
            }
            b.addAction(action(R.string.notif_close, ACTION_CLOSE, 2))
            nm.notify(ID, b.build())
        } catch (e: Exception) {
            // No permission, or notifications are blocked: the bar shows the same things.
        }
    }

    fun cancel() {
        try {
            nm.cancel(ID)
        } catch (e: Exception) {
            // nothing to cancel
        }
    }

    private fun action(label: Int, what: String, code: Int): Notification.Action {
        val pi = PendingIntent.getBroadcast(
            context, code, Intent(context, Receiver::class.java).setAction(what),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, context.getString(label), pi).build()
    }

    /** The notification's buttons. Not exported: only our own pending intents reach it. */
    class Receiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val h = Harness.instance ?: return
            when (intent.action) {
                ACTION_STOP -> h.stopTask("notification")
                ACTION_CLOSE -> h.closeSession("notification")
            }
        }
    }

    companion object {
        const val CHANNEL = "session"
        const val ID = 7
        const val ACTION_STOP = "dev.zenithblue.freefall.STOP"
        const val ACTION_CLOSE = "dev.zenithblue.freefall.CLOSE"
    }
}
