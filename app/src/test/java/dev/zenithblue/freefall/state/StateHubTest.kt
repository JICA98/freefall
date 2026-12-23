package dev.zenithblue.freefall.state

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the app answers to `get_state` while it knows of changes it has not read yet. */
class StateHubTest {
    private val sent = ArrayList<JsonObject>()
    private val hub = StateHub { sent.add(Json.parseToJsonElement(it).jsonObject) }

    private fun built(seq: Long, text: String, stable: Boolean = true) = BuiltState(
        ScreenState(seq, "com.android.settings", ".Settings", false, 0, stable, false, false, 1L, 2L, listOf(UiNode("e1", "btn", text, "", "", 0, 0, 100, 100, "c"))),
        emptyMap(), emptyList(), 1080, 2400,
    )

    private fun answer(idle: Boolean): JsonObject? = hub.fullNow(idle)?.let { Json.parseToJsonElement(it).jsonObject }

    @Test
    fun beforeTheFirstBuildThereIsNothingToAnswerWith() {
        assertNull(hub.fullNow(idle = true))
    }

    @Test
    fun aScreenAtRestIsAnsweredAsItIs() {
        hub.buildStarted()
        hub.publish(built(1, "Display"))
        sent.clear()
        val a = answer(idle = true)!!
        assertTrue(a["stable"]!!.jsonPrimitive.boolean)
        assertEquals(1L, a["seq"]!!.jsonPrimitive.long)
        // Nothing more is owed: the same screen built again is not sent again.
        hub.buildStarted()
        assertEquals(StateHub.Sent.NONE, hub.publish(built(2, "Display")))
        assertTrue(sent.isEmpty())
    }

    @Test
    fun whileAnEventWaitsToBeReadTheOldScreenIsNotCalledStableAndTheNewOneFollowsInFull() {
        hub.buildStarted()
        hub.publish(built(1, "Display"))
        sent.clear()
        val a = answer(idle = false)!!
        assertFalse(a["stable"]!!.jsonPrimitive.boolean)
        assertEquals(1L, a["seq"]!!.jsonPrimitive.long)
        hub.buildStarted()
        assertEquals(StateHub.Sent.FULL, hub.publish(built(2, "Battery")))
        assertEquals("state", sent.single()["type"]!!.jsonPrimitive.content)
        assertTrue(sent.single()["stable"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun whoeverAskedGetsAnAnswerEvenWhenTheScreenTurnsOutToBeTheSame() {
        hub.buildStarted()
        hub.publish(built(1, "Display"))
        sent.clear()
        assertFalse(answer(idle = false)!!["stable"]!!.jsonPrimitive.boolean)
        hub.buildStarted()
        // Without the request this build would have been sent to nobody.
        assertEquals(StateHub.Sent.FULL, hub.publish(built(2, "Display")))
        assertTrue(sent.single()["stable"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun duringAWalkTheOldScreenIsNotCalledStable() {
        hub.buildStarted()
        hub.publish(built(1, "Display"))
        hub.buildStarted()      // the walk for the next screen is under way; on a slow phone it takes seconds
        assertFalse(answer(idle = true)!!["stable"]!!.jsonPrimitive.boolean)
        hub.publish(built(2, "Battery"))
        assertTrue(answer(idle = true)!!["stable"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun whileASecondLookIsDueTheScreenIsNotCalledStable() {
        hub.buildStarted()
        hub.publish(built(1, "Display"), lookAgain = true)
        assertFalse(answer(idle = true)!!["stable"]!!.jsonPrimitive.boolean)
        hub.buildStarted()
        hub.publish(built(2, "Display"), lookAgain = false)
        assertTrue(answer(idle = true)!!["stable"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun aBuildThatFailedDoesNotLeaveTheScreenUnsettledForGood() {
        hub.buildStarted()
        hub.publish(built(1, "Display"))
        hub.buildStarted()
        hub.buildEnded()
        assertTrue(answer(idle = true)!!["stable"]!!.jsonPrimitive.boolean)
    }
}
