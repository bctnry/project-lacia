package dev.lacia.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormVerifierTest {

    private val plan = PlanItem(
        name = "Chicken Alfredo Pasta",
        fields = mapOf(
            "servings" to "2 servings",
            "preparationTime" to "10 mins",
        ),
        index = 0,
        total = 3,
    )

    private fun tap(element: String) = WireAction(
        "tap",
        LinkedHashMap(mapOf("kind" to "tap", "x" to 540, "y" to 2000, "element" to element, "raw" to "{}")),
    )

    private val editableScreen = "app=com.flauschcode.broccoli\n[1] EditText \"Name\" center=(540,400) editable"

    @Test
    fun saveTapAgainstWrongFieldIsRewrittenToNoteAndTrailingActionsDrop() {
        val actions = listOf(tap("Save"), WireAction("done", LinkedHashMap(mapOf("kind" to "done", "reply" to "saved", "raw" to "{}"))))
        val result = FormVerifier.apply(
            actions,
            goal = "Add the following recipes into the Broccoli app",
            notes = "",
            screen = editableScreen,
            plan = plan,
        ) { """{"ok": false, "what": "servings says 5, goal says 2"}""" }
        assertEquals(1, result.size)
        assertEquals("note", result[0].kind)
        assertTrue(result[0].fields["text"].toString().contains("verify: save refused"))
        assertTrue(result[0].fields["text"].toString().contains("servings says 5"))
    }

    @Test
    fun saveTapPassesThroughWhenVerifierAgrees() {
        val actions = listOf(tap("Save"))
        val result = FormVerifier.apply(
            actions, "goal", "", editableScreen, plan,
        ) { """{"ok": true}""" }
        assertEquals(actions, result)
    }

    @Test
    fun thirdRefusalFailsOpen() {
        val notes = "verify: save refused — one\nverify: save refused — two\nverify: save refused — three"
        val actions = listOf(tap("Save"))
        val result = FormVerifier.apply(
            actions, "goal", notes, editableScreen, plan,
        ) { """{"ok": false, "what": "still wrong"}""" }
        assertEquals(actions, result)
    }

    @Test
    fun noEditableFieldsMeansNoVerdict() {
        val actions = listOf(tap("Save"))
        var called = false
        val result = FormVerifier.apply(
            actions, "goal", "", "app=org.tasks\n[1] TextView \"Tasks\"", plan,
        ) { called = true; """{"ok": false}""" }
        assertEquals(actions, result)
        assertTrue("verifier must not run without an open form", !called)
    }

    @Test
    fun noPlanNoVerdict() {
        val actions = listOf(tap("Save"))
        val result = FormVerifier.apply(
            actions, "goal", "", editableScreen, null,
        ) { """{"ok": false}""" }
        assertEquals(actions, result)
    }

    @Test
    fun nonSaveActionsAreUntouched() {
        val actions = listOf(tap("Ingredients"))
        val result = FormVerifier.apply(
            actions, "goal", "", editableScreen, plan,
        ) { throw AssertionError("verifier must not run for non-save actions") }
        assertEquals(actions, result)
    }

    @Test
    fun verifierFailureFailsOpen() {
        val cases: List<(String) -> String?> = listOf(
            { null },
            { "not json" },
            { """{"unrelated": 1}""" },
        )
        for (askFn in cases) {
            val result = FormVerifier.apply(
                listOf(tap("Save")), "goal", "", editableScreen, plan,
                ask = { askFn(it) },
            )
            assertEquals("tap", result.single().kind)
        }
    }

    @Test
    fun planExhaustedMeansNoMoreVerification() {
        val done = plan.copy(index = plan.total)
        val result = FormVerifier.apply(
            listOf(tap("Save")), "goal", "", editableScreen, done,
        ) { """{"ok": false, "what": "anything"}""" }
        assertEquals("tap", result.single().kind)
    }

    @Test
    fun killSwitchDisablesVerification() {
        val result = FormVerifier.apply(
            listOf(tap("Save")), "goal", "", editableScreen, plan,
            enabled = false,
        ) { throw AssertionError("verifier must not run when disabled") }
        assertEquals("tap", result.single().kind)
    }
}
