package dev.zenithblue.freefall.ui

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.zenithblue.freefall.Harness
import dev.zenithblue.freefall.R
import dev.zenithblue.freefall.arbiter.AgentState

/**
 * The Quick Settings tile (docs/08 §7): a tap opens the bar, a tap while the bar is open and
 * the agent runs stops the task, and a long press opens the settings (the system does that
 * through the QS_TILE_PREFERENCES filter on SettingsActivity).
 */
class FreefallTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        val t = SystemClock.elapsedRealtimeNanos()
        val h = Harness.instance
        if (h == null) {
            // The accessibility service is off: the app explains how to switch it on.
            val intent = Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
                } else {
                    @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                    startActivityAndCollapse(intent)
                }
            } catch (e: Exception) {
                // The tile stays as it is.
            }
            return
        }
        h.onTile(t)
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val h = Harness.instance
        val open = h != null && h.sessionOpen
        tile.state = if (open && h?.arbiter?.state != AgentState.STOPPED) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.app_name)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                h == null -> getString(R.string.tile_off)
                !open -> getString(R.string.tile_closed)
                h.arbiter.state == AgentState.STOPPED -> getString(R.string.tile_stopped)
                h.overlay.isExpanded && h.arbiter.state == AgentState.RUNNING -> getString(R.string.tile_tap_stop)
                else -> getString(R.string.tile_open)
            }
        }
        tile.updateTile()
    }
}
