package dev.lacia.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DoneVerifierTest {

    private fun done(reply: String = "done") = WireAction(
        "done",
        LinkedHashMap(mapOf("kind" to "done", "reply" to reply, "raw" to "{}")),
    )

    private fun note(text: String) = WireAction(
        "note",
        LinkedHashMap(mapOf("kind" to "note", "text" to text, "raw" to "{}")),
    )

    @Test
    fun questionGoalsAreNeverVerified() {
        assertFalse(DoneVerifier.shouldVerify("What is on my calendar tomorrow?"))
        assertFalse(DoneVerifier.shouldVerify("List the notes in Markor"))
        assertTrue(DoneVerifier.shouldVerify("Create a calendar event on 2023-10-29"))
        // Destructive goals are never verified: a deletion's evidence is absence. Same gate
        // as the on-device loop (DESTRUCTIVE_GOAL), so hosted and on-device agree.
        assertFalse(DoneVerifier.shouldVerify("Delete all tasks that are done"))
        assertFalse(DoneVerifier.shouldVerify("Remove the duplicate recipe"))
        assertTrue(DoneVerifier.shouldVerify("Take one photo."))
    }

    @Test
    fun destructiveDoneIsNeverSentToTheVerifier() {
        var asked = 0
        val result = DoneVerifier.apply(
            listOf(done()),
            goal = "Delete all notes in Markor",
            notes = "",
            screen = "app=markor",
        ) { asked++; """{"ok": true}""" }
        assertEquals(0, asked)
        assertEquals("done", result.single().kind)
    }

    @Test
    fun refusalCountToleratesBulletPrefixes() {
        val notes = "- verify: done refused — missing the date\n- some other note\nverify: done refused — wrong title"
        assertEquals(2, DoneVerifier.refusalCount(notes))
    }

    @Test
    fun donePassesThroughWhenTheVerifierAgrees() {
        val result = DoneVerifier.apply(
            listOf(done()),
            goal = "Create a calendar event",
            notes = "",
            screen = "app=calendar",
        ) { """{"ok": true}""" }
        assertEquals("done", result.single().kind)
    }

    @Test
    fun doneIsRewrittenToARefusalNoteWhenTheVerifierRejects() {
        val result = DoneVerifier.apply(
            listOf(done()),
            goal = "Create a calendar event",
            notes = "",
            screen = "app=calendar",
        ) { """{"ok": false, "what": "the event was never saved"}""" }
        assertEquals("note", result.single().kind)
        assertTrue(result.single().fields["text"].toString().contains("done refused"))
        assertTrue(result.single().fields["text"].toString().contains("the event was never saved"))
    }

    @Test
    fun thirdRefusalIsAllowedThrough() {
        val notes = "verify: done refused — one\nverify: done refused — two\nverify: done refused — three"
        val result = DoneVerifier.apply(
            listOf(done()),
            goal = "Create a calendar event",
            notes = notes,
            screen = "app=calendar",
        ) { """{"ok": false, "what": "still wrong"}""" }
        assertEquals("done", result.single().kind)
    }

    @Test
    fun verifierFailureFailsOpen() {
        val cases: List<(String) -> String?> = listOf(
            { null },                 // transport/model failure
            { "not json at all" },    // unparseable
            { """{"unrelated": 1}""" }, // no ok field
        )
        for (ask in cases) {
            val result = DoneVerifier.apply(
                listOf(done()),
                goal = "Create a calendar event",
                notes = "",
                screen = "app=calendar",
                ask = { ask(it) },
            )
            assertEquals("done", result.single().kind)
        }
    }

    @Test
    fun nonDoneActionsAreUntouched() {
        val actions = listOf(note("hello"))
        val result = DoneVerifier.apply(
            actions,
            goal = "Create a calendar event",
            notes = "",
            screen = "app=calendar",
        ) { throw AssertionError("verifier must not run without a done action") }
        assertEquals(actions, result)
    }

    @Test
    fun killSwitchDisablesVerification() {
        val result = DoneVerifier.apply(
            listOf(done()),
            goal = "Create a calendar event",
            notes = "",
            screen = "app=calendar",
            enabled = false,
        ) { throw AssertionError("verifier must not run when disabled") }
        assertEquals("done", result.single().kind)
    }
}
