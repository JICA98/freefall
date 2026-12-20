package dev.zenithblue.freefall.bench

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.Target
import dev.zenithblue.freefall.state.ScreenState

/**
 * The stand-in for the model in the benchmark (docs/05): no reasoning, it taps the element
 * whose text is TARGET. Local mode runs it inside the app; remote mode uses tools/controller.py.
 */
object DummyExecutor {
    const val TARGET_TEXT = "TARGET"

    fun decide(state: ScreenState): Action? {
        for (n in state.nodes) if (n.text == TARGET_TEXT) return Action.Tap(Target.Id(n.id))
        return null
    }
}
