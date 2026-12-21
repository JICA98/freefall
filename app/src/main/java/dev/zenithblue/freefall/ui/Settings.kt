package dev.zenithblue.freefall.ui

import dev.zenithblue.freefall.exec.ModelStore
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

    // ---- the product UI (docs/08 §8) -----------------------------------------------------

    /** Free text the user gives the planner; sent in `hello`. */
    var customInstructions: String
        get() = prefs.getString(KEY_INSTRUCTIONS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_INSTRUCTIONS, value.trim().take(MAX_INSTRUCTIONS)).apply()

    /** "deliberate", "balanced" or "fast": how the finger moves (overlay/FingerPlan.kt). */
    var actionSpeed: String
        get() = prefs.getString(KEY_SPEED, "balanced") ?: "balanced"
        set(value) = prefs.edit().putString(KEY_SPEED, value).apply()

    /**
     * Where the on-device model is downloaded from, and what its SHA-256 must be (Developer →
     * On-device model). Until something else is entered: the model of docs/10 on Hugging Face.
     */
    var modelUrl: String
        get() = prefs.getString(KEY_MODEL_URL, null)?.takeIf { it.isNotBlank() } ?: ModelStore.MODEL_URL
        set(value) = prefs.edit().putString(KEY_MODEL_URL, value).apply()

    var modelSha256: String
        get() = prefs.getString(KEY_MODEL_SHA, null)?.takeIf { it.isNotBlank() } ?: ModelStore.MODEL_SHA256
        set(value) = prefs.edit().putString(KEY_MODEL_SHA, value).apply()

    /** "device", "cloud" or "auto": who picks each step (exec/ExecutorHost.plan). */
    var executor: String
        get() = prefs.getString(KEY_EXECUTOR, "auto") ?: "auto"
        set(value) = prefs.edit().putString(KEY_EXECUTOR, value).apply()

    /** Reply text size on the bar, in sp. */
    var replyTextSp: Int
        get() = prefs.getInt(KEY_REPLY_SP, 14).coerceIn(12, 20)
        set(value) = prefs.edit().putInt(KEY_REPLY_SP, value.coerceIn(12, 20)).apply()

    /** Opacity of the bar's background, in percent. */
    var barOpacity: Int
        get() = prefs.getInt(KEY_OPACITY, 92).coerceIn(60, 100)
        set(value) = prefs.edit().putInt(KEY_OPACITY, value.coerceIn(60, 100)).apply()

    /** "system" (the phone's own accent on Android 12+), or one of the names in overlay/Palette.kt. */
    var accent: String
        get() = prefs.getString(KEY_ACCENT, "system") ?: "system"
        set(value) = prefs.edit().putString(KEY_ACCENT, value).apply()

    /** Take control back after the user stopped touching, with a countdown they can cancel. */
    var autoResume: Boolean
        get() = prefs.getBoolean(KEY_AUTO_RESUME, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_RESUME, value).apply()

    /** "auto", "always" or "never": whether the bar stays expanded while the agent works. */
    var keepExpanded: String
        get() = prefs.getString(KEY_KEEP_EXPANDED, "auto") ?: "auto"
        set(value) = prefs.edit().putString(KEY_KEEP_EXPANDED, value).apply()

    /** Shows the Developer screen (everything the M1 main screen had). */
    var developer: Boolean
        get() = prefs.getBoolean(KEY_DEVELOPER, false)
        set(value) = prefs.edit().putBoolean(KEY_DEVELOPER, value).apply()

    var onboarded: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDED, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDED, value).apply()

    /** Where the bar was left: "top_center", "top_left", "top_right" or "bottom". */
    var barPosition: String
        get() = prefs.getString(KEY_BAR_POS, "top_center") ?: "top_center"
        set(value) = prefs.edit().putString(KEY_BAR_POS, value).apply()

    /** False after "Close Freefall": the bar and the notification stay away until Start. */
    var sessionOpen: Boolean
        get() = prefs.getBoolean(KEY_SESSION, true)
        set(value) = prefs.edit().putBoolean(KEY_SESSION, value).apply()

    /** The last tasks, newest first, as written by task/TaskLog.kt. */
    var taskLog: String
        get() = prefs.getString(KEY_TASKS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TASKS, value).apply()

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
        private const val KEY_INSTRUCTIONS = "custom_instructions"
        private const val KEY_SPEED = "action_speed"
        private const val KEY_EXECUTOR = "executor"
        private const val KEY_MODEL_URL = "model_url"
        private const val KEY_MODEL_SHA = "model_sha256"
        private const val KEY_REPLY_SP = "reply_text_sp"
        private const val KEY_OPACITY = "bar_opacity"
        private const val KEY_ACCENT = "accent"
        private const val KEY_AUTO_RESUME = "auto_resume"
        private const val KEY_KEEP_EXPANDED = "keep_expanded"
        private const val KEY_DEVELOPER = "developer"
        private const val KEY_ONBOARDED = "onboarded"
        private const val KEY_BAR_POS = "bar_position"
        private const val KEY_SESSION = "session_open"
        private const val KEY_TASKS = "task_log"
        const val MAX_INSTRUCTIONS = 2000

        fun parseDenylist(text: String): Set<String> =
            text.split(',', ' ', '\n', ';').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        fun isValidControllerUrl(url: String): Boolean {
            val u = url.trim().lowercase()
            return (u.startsWith("ws://") || u.startsWith("wss://")) && u.length > 6 && u.none { it.isWhitespace() }
        }
    }
}
