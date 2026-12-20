package dev.zenithblue.freefall.overlay

import dev.zenithblue.freefall.arbiter.AgentState

/**
 * What the command bar says (docs/08 §2), without any Android view. The view renders
 * [statusLine] and [reply]; everything that decides the words lives here and is unit tested.
 */
class BarModel {
    /** `status{text}` from the controller: the current step in plain words. */
    var status: String = ""
        private set

    /** The latest reply: `say` replaces it, `say` with `stream:true` appends to it. */
    var reply: String = ""
        private set

    /** The reply before the last replacement, shown faded for a moment. */
    var previousReply: String = ""
        private set

    /** What the finger is doing right now ("Opening Settings…"), when the controller sent no status. */
    var doing: String = ""

    fun onStatus(text: String) {
        status = clip(text, MAX_STATUS)
    }

    fun onSay(text: String, stream: Boolean) {
        if (stream) {
            reply = (reply + text).takeLast(MAX_REPLY)
        } else {
            previousReply = reply
            // Not trimmed at the end: a streamed piece may follow, and it starts where this one stops.
            reply = text.trimStart().take(MAX_REPLY)
        }
    }

    /** The user sent something new: the old answer no longer belongs on the bar. */
    fun onUserText() {
        previousReply = ""
        reply = ""
        status = ""
        doing = ""
    }

    /**
     * The one line of the collapsed capsule.
     * @param countdown seconds left of an auto-resume countdown, or 0
     */
    fun statusLine(agent: AgentState, working: Boolean, listening: Boolean, countdown: Int = 0): String = when {
        agent == AgentState.STOPPED -> STOPPED
        agent == AgentState.PAUSED_BY_USER -> if (countdown > 0) "Resuming in $countdown… touch to stay in control" else PAUSED
        listening -> LISTENING
        status.isNotEmpty() -> status
        working && doing.isNotEmpty() -> doing
        reply.isNotEmpty() -> lastLine(reply)
        else -> READY
    }

    companion object {
        const val READY = "Ready"
        const val PAUSED = "Paused – you're in control"
        const val STOPPED = "Stopped"
        const val LISTENING = "Listening…"
        const val MAX_STATUS = 80
        const val MAX_REPLY = 600

        fun clip(text: String, max: Int): String {
            val t = text.trim()
            return if (t.length > max) t.take(max - 1).trimEnd() + "…" else t
        }

        fun lastLine(text: String): String =
            text.trim().lines().lastOrNull { it.isNotBlank() }?.trim()?.let { clip(it, MAX_STATUS) }.orEmpty()

        /** Plain words for an action, for the status line while the finger works. */
        fun describe(effect: FingerEffect): String = when (effect) {
            is FingerEffect.Tap -> "Tapping…"
            is FingerEffect.LongPress -> "Pressing and holding…"
            is FingerEffect.Swipe -> "Scrolling…"
            is FingerEffect.Type -> "Typing…"
            is FingerEffect.Key -> when (effect.key.wire) {
                "back" -> "Going back…"
                "home" -> "Going to the home screen…"
                else -> "Pressing ${effect.key.wire.replace('_', ' ')}…"
            }
            is FingerEffect.OpenApp -> "Opening ${effect.label}…"
            FingerEffect.None -> ""
        }
    }
}
