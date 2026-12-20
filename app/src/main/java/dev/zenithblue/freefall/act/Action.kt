package dev.zenithblue.freefall.act

/** Where an action lands: an element id from a ScreenState, or a point in 0–1000 screen units. */
sealed class Target {
    data class Id(val id: String) : Target()
    data class Point(val x: Int, val y: Int) : Target()
}

enum class Dir { UP, DOWN, LEFT, RIGHT }

enum class KeyName(val wire: String) {
    BACK("back"),
    HOME("home"),
    RECENTS("recents"),
    NOTIFICATIONS("notifications"),
    QUICK_SETTINGS("quick_settings"),
    ENTER("enter"),
}

/** One action of docs/04-protocol.md. Also the executor's output format in later milestones. */
sealed class Action {
    data class Tap(val target: Target) : Action()
    data class LongPress(val target: Target) : Action()
    data class Type(val id: String?, val text: String, val submit: Boolean) : Action()
    data class Scroll(val id: String?, val dir: Dir) : Action()
    data class Swipe(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val ms: Int) : Action()
    data class Key(val key: KeyName) : Action()
    /**
     * `open_app` takes a package name or an app's name as the launcher shows it. The parser
     * fills [pkg] for the first form and [label] (with an empty [pkg]) for the second; the
     * dispatcher then looks the name up and fills [pkg] and [activity].
     */
    data class OpenApp(val pkg: String, val label: String? = null, val activity: String? = null) : Action()
    data class OpenUrl(val url: String) : Action()
    data class WaitMs(val ms: Int) : Action()
    object WaitStable : Action()
    data class Done(val result: String) : Action()
    data class Escalate(val reason: String) : Action()

    /** True when running the action can change what is on the device. */
    val touchesDevice: Boolean
        get() = when (this) {
            is WaitMs, WaitStable, is Done, is Escalate -> false
            else -> true
        }

    /** Short name used in logs and the timeline. */
    val name: String
        get() = when (this) {
            is Tap -> "tap"
            is LongPress -> "long_press"
            is Type -> "type"
            is Scroll -> "scroll"
            is Swipe -> "swipe"
            is Key -> "key"
            is OpenApp -> "open_app"
            is OpenUrl -> "open_url"
            is WaitMs, WaitStable -> "wait"
            is Done -> "done"
            is Escalate -> "escalate"
        }
}

class BadActionException(message: String) : Exception(message)
