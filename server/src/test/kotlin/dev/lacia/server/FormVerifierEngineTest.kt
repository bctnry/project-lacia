package dev.lacia.server

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The full decide path with a scripted model: first the agent's reply, then whatever the
 * verifier call asks for. The form verifier must interpose between them.
 */
class FormVerifierEngineTest {

    private class ScriptedModelClient(replies: List<String>) : ModelClient {
        private val queue = ArrayDeque(replies)
        var calls = 0
        override fun complete(system: String, prompt: String, imageBase64: String?): ModelReply {
            calls += 1
            val reply = queue.removeFirstOrNull() ?: error("scripted model ran out of replies")
            return ModelReply(content = reply, promptTokens = 10, completionTokens = 5)
        }
    }

    private fun request(screen: String, notes: String = ""): DecideRequest = DecideRequest(
        requestId = "req-1",
        episodeId = "episode-1",
        goal = "Add the following recipes into the Broccoli app:\nRecipe: Soup\n servings: 4",
        originalUtterance = "Add the following recipes into the Broccoli app",
        today = "Sunday, October 15, 2023",
        installedApps = listOf("Broccoli"),
        browsers = emptyList(),
        step = 4,
        screen = screen,
        screenshotJpeg = null,
        history = emptyList(),
        notes = notes,
        unchanged = false,
        plan = PlanItem(
            name = "Soup",
            fields = mapOf("servings" to "4"),
            index = 0,
            total = 1,
        ),
    )

    private val editableScreen =
        "app=com.flauschcode.broccoli\n[1] EditText \"Name\" editable center=(540,400)\n[2] EditText \"Servings\" editable center=(540,600)\n[3] Button \"Save\" center=(540,2000)"

    @Test
    fun prematureSaveIsRewrittenIntoACorrectiveNote() {
        val client = ScriptedModelClient(
            listOf(
                """{"action":"tap","x":540,"y":2000,"element":"Save"}""", // the model's save tap
                """{"ok": false, "what": "servings says 2, goal says 4"}""", // the verifier disagrees
            ),
        )
        val decided = ModelDecideEngine(client).decide(request(editableScreen))
        assertEquals(2, client.calls)
        assertEquals(1, decided.actions.size)
        assertEquals("note", decided.actions[0].kind)
        assertEquals(true, decided.actions[0].fields["text"].toString().contains("save refused"))
    }

    @Test
    fun verifiedSavePassesThroughUnchanged() {
        val client = ScriptedModelClient(
            listOf(
                """{"action":"tap","x":540,"y":2000,"element":"Save"}""",
                """{"ok": true}""",
            ),
        )
        val decided = ModelDecideEngine(client).decide(request(editableScreen))
        assertEquals(2, client.calls)
        assertEquals("tap", decided.actions.single().kind)
        assertEquals(true, decided.actions.single().fields["planVerified"])
    }
}
