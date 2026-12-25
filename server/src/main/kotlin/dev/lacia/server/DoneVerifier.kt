package dev.lacia.server

/**
 * The hosted twin of the on-device goal verifier (PhoneUseSkill.verifyGoal): before a
 * `done` action reaches the phone, one extra model call judges whether the goal is
 * actually satisfied on the screen the episode left behind. When it is not, the `done`
 * is rewritten into a `note` the client records and the episode continues — the same
 * contract the on-device loop uses, so the prompts stay in lockstep.
 *
 * Design rules, copied from the on-device original on purpose:
 *   * only goals that leave an artifact are judged (question goals and list/read tasks
 *     are answered from screen evidence; judging them against a "done" screen refused
 *     hundreds of correct finishes);
 *   * the model's own proof is not trusted;
 *   * after three refusals the episode is allowed to stop (fail-open) — a verifier that
 *     never yields turns correct episodes into budget-eating loops;
 *   * a verifier that fails to answer is not a reason to hold the goal hostage
 *     (fail-open).
 *
 * Statelessness: the decide call is stateless, so the refusal count is recovered from
 * the `notes` the client appends — every refusal writes the marker below, and
 * [refusalCount] reads it back.
 */
internal object DoneVerifier {

    /** Marker the refusal note carries; the client records it verbatim into notes. */
    const val MARKER = "verify: done refused"

    /** Question goals are answered from the screen, not judged after it. */
    private val QUESTION_GOAL = Regex("(?i)^\\s*(how|what|which|when|where|who|list)\\b")

    // Goals that produce an on-screen artifact; the wording is the on-device list.
    private val ACTION_GOAL = Regex(
        "(?i)^\\s*(delete|create|add|remove|move|copy|turn|set|send|open|install|play|record|" +
            "schedule|edit|rename|toggle|stop|start|launch|enable|disable|mark|reply|compose|" +
            "update|clear|write|save|change|pause|resume|like|subscribe|download|upload|share|" +
            "complete|undo|modify|adjust|configure|fill|enter|input|paste|export|close|navigate|" +
            "select|deselect|check|uncheck|mute|unmute|block|forward|repeat|restart|replay|skip|" +
            "shuffle|pin|unpin|cancel|decline|accept|confirm|approve|deny|apply|submit|publish|" +
            "post|take|make|snap|empty)\\b",
    )

    // Goals whose success is the ABSENCE of an artifact: the on-device loop skips both the
    // proof gate and the goal verifier for these, because a deletion's only screen evidence
    // is absence — gating a correct delete loops the model into wandering or over-deleting.
    private val DESTRUCTIVE_GOAL = Regex("(?i)^\\s*(delete|remove|clear|empty)\\b")

    fun shouldVerify(goal: String): Boolean =
        !QUESTION_GOAL.containsMatchIn(goal) && ACTION_GOAL.containsMatchIn(goal) &&
            !DESTRUCTIVE_GOAL.containsMatchIn(goal)

    /** How many times the verifier already refused this episode, per the client's notes. */
    fun refusalCount(notes: String): Int =
        notes.lineSequence().count { it.contains(MARKER) }

    fun system(): String =
        "You verify one completed step of a phone automation. Be strict about the VALUES " +
            "(quantities, times, names, numbers), ignore cosmetic spacing and case, and know " +
            "that list content that is not part of the expected item is noise. Reply with " +
            "exactly one JSON object and nothing else."

    fun prompt(goal: String, screen: String): String = buildString {
        append("The task the agent was given:\n").append(goal.take(600)).append('\n')
        append("\nThe phone screen the agent left, after reporting the task done:\n")
            .append(screen.take(2_400)).append('\n')
        append(
            "\nQuestion: is this goal fully satisfied on this screen? Compare every " +
                "value the goal names (titles, quantities, amounts, recipients) against what " +
                "the screen shows; ignore cosmetic wording and case. If a visible list is cut " +
                "off, judge on what is visible plus scrollable hints.\n" +
                "Reply with exactly one JSON object:\n{\"ok\":true}\nor\n" +
                "{\"ok\":false,\"what\":\"the missing or wrong part, in one short sentence\"}",
        )
    }

    data class Verdict(val ok: Boolean, val what: String)

    /** null when the reply carries no usable verdict — callers fail open on null. */
    fun parseVerdict(reply: String): Verdict? {
        val start = reply.indexOf('{')
        val end = reply.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = runCatching { org.json.JSONObject(reply.substring(start, end + 1)) }.getOrNull()
            ?: return null
        if (!json.has("ok")) return null
        return Verdict(json.optBoolean("ok", true), json.optString("what"))
    }

    /**
     * Rewrites a terminal `done` into a corrective `note` when the verifier rejects it.
     * [ask] runs one verifier completion and returns its reply text (null on transport or
     * model failure — treated as unverifiable, i.e. fail-open). Anything else passes
     * through untouched.
     */
    private val enabledByEnv: Boolean
        get() = System.getenv("LACIA_VERIFY_DONE")?.trim()?.lowercase() !in setOf("0", "false", "off")

    fun apply(
        actions: List<WireAction>,
        goal: String,
        notes: String,
        screen: String,
        enabled: Boolean = enabledByEnv,
        ask: (String) -> String?,
    ): List<WireAction> {
        if (!enabled) return actions
        val doneIndex = actions.indexOfFirst { it.kind == "done" }
        if (doneIndex < 0) return actions
        if (!shouldVerify(goal)) return actions
        if (refusalCount(notes) >= 3) return actions
        val reply = runCatching { ask(prompt(goal, screen)) }.getOrNull() ?: return actions
        val verdict = reply.let(::parseVerdict) ?: return actions
        if (verdict.ok) return actions
        val what = verdict.what.ifBlank { "part of the goal looks unmet" }.take(240)
        val text = "$MARKER — $what. Complete the missing part, then give done with fresh proof."
        val fields = LinkedHashMap<String, Any?>()
        fields["kind"] = "note"
        fields["text"] = text
        fields["raw"] = org.json.JSONObject().put("action", "note").put("text", text).toString()
        return actions.mapIndexed { i, action ->
            if (i == doneIndex) WireAction("note", fields) else action
        }
    }
}
