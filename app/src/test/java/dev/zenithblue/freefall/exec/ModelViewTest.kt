package dev.zenithblue.freefall.exec

import dev.zenithblue.freefall.act.Action
import dev.zenithblue.freefall.act.Dir
import dev.zenithblue.freefall.act.Target
import dev.zenithblue.freefall.state.Fixtures
import dev.zenithblue.freefall.state.ScreenState
import dev.zenithblue.freefall.state.ScreenStateBuilder
import dev.zenithblue.freefall.state.UiNode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelViewTest {
    private fun state(vararg nodes: UiNode, pkg: String = "com.x", trunc: Boolean = false) =
        ScreenState(7, pkg, ".Main", false, 0, true, false, trunc, 0L, 1L, nodes.toList())

    /** Stable ids on purpose not in reading order, the way a real session hands them out. */
    private val screen = state(
        UiNode("e41", "btn", "Bottom", "", "", 0, 900, 1000, 950, "c"),
        UiNode("e3", "edit", "wifi", "", "query", 100, 50, 900, 100, "ceF"),
        UiNode("e17", "btn", "", "Back", "", 0, 50, 100, 100, "c"),
        UiNode("e2", "list", "", "", "results", 0, 100, 1000, 900, "s", 1),
        UiNode("e9", "txt", "Wi-Fi", "", "", 150, 120, 800, 160),
    )

    @Test
    fun idsAreRenumberedByTopThenLeft() {
        val view = ModelView.of(screen)
        assertEquals(listOf("e1", "e2", "e3", "e4", "e5"), view.nodes.map { it.id })
        assertEquals(listOf("Back", "wifi", "results", "Wi-Fi", "Bottom"), view.nodes.map { it.desc.ifEmpty { it.text.ifEmpty { it.rid } } })
        assertEquals("e17", view.stableId("e1"))
        assertEquals("e3", view.stableId("e2"))
        assertEquals("e41", view.stableId("e5"))
        assertNull(view.stableId("e6"))
        assertNull(view.stableId("e41")) // a stable id is not a model id
    }

    @Test
    fun modelIdAndStableIdRoundTrip() {
        val built = Fixtures.build(ScreenStateBuilder(), Fixtures.settingsHome())
        val view = ModelView.of(built.state)
        assertEquals(built.state.n, view.n)
        for (node in built.state.nodes) {
            val modelId = view.modelId(node.id)!!
            assertEquals(node.id, view.stableId(modelId))
            // Same element, only the id differs.
            assertEquals(node, view.nodes.single { it.id == modelId }.copy(id = node.id))
        }
        for (i in 1..view.n) assertEquals("e$i", view.modelId(view.stableId("e$i")!!))
        // Reading order: no node comes before one that is higher up, or level with it and further left.
        val order = view.nodes.map { it.y1 * 10_000 + it.x1 }
        assertEquals(order.sorted(), order)
    }

    @Test
    fun screenJsonHasOnlyTheTrainedKeys() {
        val json = ModelView.of(screen).screen()
        assertEquals(listOf("pkg", "n", "trunc", "nodes"), json.keys.toList())
        val allowed = setOf("id", "r", "t", "d", "rid", "b", "f", "w")
        for (n in json["nodes"]!!.jsonArray) assertTrue((n as JsonObject).keys.all { it in allowed })
        assertEquals(
            """{"id":"e1","r":"btn","d":"Back","b":[0,50,100,100],"f":"c"}""",
            json["nodes"]!!.jsonArray[0].toString(),
        )
        assertEquals("""{"id":"e3","r":"list","rid":"results","b":[0,100,1000,900],"f":"s","w":1}""", json["nodes"]!!.jsonArray[2].toString())
    }

    @Test
    fun promptIsTheTrainedTemplateCharacterForCharacter() {
        val small = state(UiNode("e8", "btn", "OK", "", "", 400, 500, 600, 560, "c"))
        val view = ModelView.of(small)
        val last = listOf(Json.parseToJsonElement("""{"open_app":"Settings"}"""))
        val user = ModelPrompt.user("Tap OK", "Turn on \"Wi-Fi\"", last, view)
        assertEquals(
            """{"subgoal":"Tap OK","goal":"Turn on \"Wi-Fi\"","last":[{"open_app":"Settings"}],""" +
                """"screen":{"pkg":"com.x","n":1,"trunc":false,"nodes":[{"id":"e1","r":"btn","t":"OK","b":[400,500,600,560],"f":"c"}]}}""",
            user,
        )
        val prompt = ModelPrompt.build("SYSTEM TEXT", user)
        assertEquals(
            "<|im_start|>system\nSYSTEM TEXT<|im_end|>\n<|im_start|>user\n$user<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n",
            prompt,
        )
        assertTrue(prompt.startsWith(ModelPrompt.fixedPrefix("SYSTEM TEXT")))
        // The part that stays the same between steps comes before the screen, for the model's cache.
        assertTrue(user.indexOf("\"goal\"") < user.indexOf("\"screen\"") && user.indexOf("\"last\"") < user.indexOf("\"screen\""))
        assertEquals(48, ModelPrompt.MAX_TOKENS)
    }

    @Test
    fun outputIdsAreMappedBackToStableIds() {
        val view = ModelView.of(screen)
        assertEquals(listOf(Action.Tap(Target.Id("e17"))), view.parseOutput("""{"a":[{"tap":"e1"}]}"""))
        assertEquals(
            listOf(Action.Type("e3", "wifi calling", true), Action.Scroll("e2", Dir.DOWN), Action.LongPress(Target.Id("e41"))),
            view.parseOutput("""{"a":[{"type":{"id":"e2","text":"wifi calling","submit":true}},{"scroll":{"id":"e3","dir":"down"}},{"long_press":"e5"}]}<|im_end|>"""),
        )
        // Actions without ids pass through; text that looks like an id is not touched.
        assertEquals(
            listOf(Action.Tap(Target.Point(500, 500)), Action.Type(null, "e1", false), Action.OpenApp("", "e2"), Action.Done("e3")),
            view.parseOutput("""{"a":[{"tap":{"x":500,"y":500}},{"type":{"text":"e1"}},{"open_app":"e2"},{"done":"e3"}]}"""),
        )
        // Whitespace and an echoed think block around the answer are fine.
        assertEquals(listOf(Action.Tap(Target.Id("e9"))), view.parseOutput("<think>\n\n</think>\n\n{\"a\":[{\"tap\":\"e4\"}]}\n<|im_end|>\n<|im_start|>"))
    }

    @Test
    fun anythingElseBecomesEscalate() {
        val view = ModelView.of(screen)
        fun escalates(out: String) {
            val actions = view.parseOutput(out)
            assertEquals(out, 1, actions.size)
            assertTrue(out, actions[0] is Action.Escalate)
        }
        escalates("""{"a":[{"tap":"e6"}]}""") // no sixth element on this screen
        escalates("""{"a":[{"tap":"e41"}]}""") // a stable id the model was never shown
        escalates("""{"a":[{"scroll":{"id":"e99","dir":"down"}}]}""")
        escalates("""{"a":[{"tap":"e1"}""") // cut off at max_tokens
        escalates("""{"a":[]}""")
        escalates("""{"a":{"tap":"e1"}}""")
        escalates("""{"a":[{"tap":"e1"}],"note":"x"}""")
        escalates("""{"actions":[{"tap":"e1"}]}""")
        escalates("""{"a":[{"fly":"e1"}]}""")
        escalates("""{"a":[{"tap":"e1","long_press":"e2"}]}""")
        escalates("I will tap the back button.")
        escalates("")
        escalates("""[{"tap":"e1"}]""")
    }

    @Test
    fun previousActionsCanBeShownInModelIds() {
        val view = ModelView.of(screen)
        val stable = Json.parseToJsonElement("""{"type":{"id":"e3","text":"wifi","submit":false}}""")
        assertEquals("""{"type":{"id":"e2","text":"wifi","submit":false}}""", view.toModelIds(stable).toString())
        assertNull(view.toModelIds(Json.parseToJsonElement("""{"tap":"e500"}"""))) // gone from this screen
        val key = Json.parseToJsonElement("""{"key":"back"}""")
        assertEquals(key, view.toModelIds(key))
        assertEquals("e17", view.toStableIds(Json.parseToJsonElement("""{"tap":"e1"}""")).jsonObject["tap"]!!.toString().trim('"'))
    }
}
