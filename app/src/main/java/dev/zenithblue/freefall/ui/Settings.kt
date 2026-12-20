package dev.zenithblue.freefall.ui

import android.content.Context
import android.content.SharedPreferences
import dev.zenithblue.freefall.a11y.EventBuffer

/**
 * User settings in app-private SharedPreferences. The controller URL and token are typed
 * into the app and never leave it except in the `hello` sent to that same URL.
 */
class Settings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("freefall", Context.MODE_PRIVATE)

    var controllerUrl: String
        get() = prefs.getString(KEY_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_URL, value.trim()).apply()

    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TOKEN, value.trim()).apply()

    var localServerEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOCAL, false)
        set(value) = prefs.edit().putBoolean(KEY_LOCAL, value).apply()

    var debounceMs: Long
        get() = prefs.getLong(KEY_DEBOUNCE, EventBuffer.DEFAULT_DEBOUNCE_MS)
            .coerceIn(EventBuffer.MIN_DEBOUNCE_MS, EventBuffer.MAX_DEBOUNCE_MS)
        set(value) = prefs.edit().putLong(KEY_DEBOUNCE, value).apply()

    /**
     * Also treat clicks, long clicks and scrolls that apps report as user activity. Off by
     * default (docs/09 §4): real touches and hardware keys always pause the agent, and pages
     * that move by themselves must not.
     */
    var eventPause: Boolean
        get() = prefs.getBoolean(KEY_EVENT_PAUSE, false)
        set(value) = prefs.edit().putBoolean(KEY_EVENT_PAUSE, value).apply()

    /** Packages the agent must not act in. Default empty. */
    var denylist: Set<String>
        get() = parseDenylist(prefs.getString(KEY_DENY, "") ?: "")
        set(value) = prefs.edit().putString(KEY_DENY, value.joinToString(",")).apply()

    companion object {
        const val LOCAL_PORT = 8765
        private const val KEY_URL = "controller_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_LOCAL = "local_server"
        private const val KEY_DEBOUNCE = "debounce_ms"
        private const val KEY_EVENT_PAUSE = "event_pause"
        private const val KEY_DENY = "denylist"

        fun parseDenylist(text: String): Set<String> =
            text.split(',', ' ', '\n', ';').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        fun isValidControllerUrl(url: String): Boolean {
            val u = url.trim().lowercase()
            return (u.startsWith("ws://") || u.startsWith("wss://")) && u.length > 6 && u.none { it.isWhitespace() }
        }
    }
}
