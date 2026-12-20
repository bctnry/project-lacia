package dev.lacia.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The on-device loop's prompt (core/router PhoneUseSkill.buildPrompt) and the hosted
 * server's prompt (InterimSystemPrompt.INTERIM_SYSTEM_PROMPT) document the same tool
 * belt to two different models. They drifted once already: the local prompt knew
 * calendar_add, the hosted one did not, and the hosted agent hand-drove a date picker
 * into a dead end while appearing to "work" (see ANDROIDWORLD_BENCHMARK_V1.md §50).
 *
 * This test pins the overlap. If it fails, either the new action is meant for both
 * loops (add it to both prompts) or one side is deliberately narrower (add it to the
 * allow-list below with a reason — do not widen the lists to make the test pass).
 */
class PromptParityTest {

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir")).absoluteFile
        while (true) {
            if (File(dir, "core/router/src/main/java/dev/lacia/core/router/phone/PhoneUseSkill.kt").isFile) {
                return dir
            }
            dir = dir.parentFile ?: error("repo root not found from ${System.getProperty("user.dir")}")
        }
    }

    private fun documentedActions(promptSource: String): Set<String> =
        Regex("\"action\":\"([a-z_]+)\"").findAll(promptSource)
            .map { it.groupValues[1] }
            .toSet()

    /** Kinds the app executes: the perform() switch plus the loop's own terminal kinds. */
    private fun executableKinds(skillSource: String): Set<String> {
        val perform = skillSource.substringAfter("private suspend fun perform(")
            .substringBefore("\n    /**")
        val fromPerform = Regex("\"([a-z_]+)\" ->").findAll(perform).map { it.groupValues[1] }.toSet()
        // handled by both loops themselves, not perform()
        return fromPerform + setOf("done", "blocked", "note", "ask", "wait")
    }

    @Test
    fun theTwoPromptsStayInSync() {
        val root = repoRoot()
        val local = documentedActions(
            File(root, "core/router/src/main/java/dev/lacia/core/router/phone/PhoneUseSkill.kt").readText(),
        )
        val hosted = documentedActions(
            File(root, "server/src/main/kotlin/dev/lacia/server/InterimSystemPrompt.kt").readText(),
        )

        // Loop-only mechanics with no meaning for the server's decide calls: the form
        // verifier, the decomposition planner, and the spoken-cadence channel. The hosted
        // loop has none of these; teaching them to the hosted model would invite calls
        // nothing executes.
        val localOnly = setOf("form_fill", "plan", "say")

        val missingFromHosted = (local - localOnly) - hosted
        assertEquals(
            "actions the on-device prompt teaches but the server prompt does not " +
                "(add them to InterimSystemPrompt.kt, or to localOnly with a reason)",
            emptySet<String>(),
            missingFromHosted,
        )

        val missingFromLocal = hosted - local
        assertEquals(
            "actions the server prompt teaches but the on-device prompt does not " +
                "(add them to buildPrompt, or to a server-only allow-list with a reason)",
            emptySet<String>(),
            missingFromLocal,
        )
    }

    @Test
    fun everyHostedActionIsExecutableByTheApp() {
        val root = repoRoot()
        val hosted = documentedActions(
            File(root, "server/src/main/kotlin/dev/lacia/server/InterimSystemPrompt.kt").readText(),
        )
        val executable = executableKinds(
            File(root, "core/router/src/main/java/dev/lacia/core/router/phone/PhoneUseSkill.kt").readText(),
        )
        val dead = hosted - executable
        assertTrue(
            "the server teaches actions the app cannot execute (they would no-op silently in " +
                "hosted mode): $dead",
            dead.isEmpty(),
        )
    }
}
