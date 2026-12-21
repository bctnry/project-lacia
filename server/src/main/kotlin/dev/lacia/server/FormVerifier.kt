package dev.lacia.server

/**
 * The hosted twin of the on-device pre-save form verifier (PhoneUseSkill.verifyForm):
 * when the model is about to tap a save-shaped control and the client told us which
 * plan item the form should hold, one extra model call judges the visible form against
 * the expected values BEFORE the save lands. A wrong save is a wrong record forever; a
 * refused save is one more screenful of work.
 *
 * Mirrors the on-device rules on purpose:
 *   * only save-shaped taps/clicks (SAVEISH) are judged;
 *   * the judge runs only while the screen shows an editable form ("editable" in the
 *     listing) — a save tap after the form already closed is not a judgement call;
 *   * three refusals then the save goes through (fail-open) — a verifier that never
 *     yields turns a task into an infinite edit loop;
 *   * a verifier that fails to answer is not a reason to block the save (fail-open);
 *   * refusals are written to notes with [MARKER] so the count survives across the
 *     stateless decide calls, and so the client can see what happened.
 *
 * The refusal drops the refused action AND everything after it in the batch: the rest of
 * the batch was composed assuming the save landed.
 */
internal object FormVerifier {

    /** Save-shaped controls, same vocabulary as the on-device loop. */
    val SAVEISH = Regex("(?i)(save|confirm|submit|ok|send|create|add|apply|delete|remove)")

    /** Marker the refusal note carries; the client records it verbatim into notes. */
    const val MARKER = "verify: save refused"

    /** Finds the item number a refusal note names ("only item K of N's values"). */
    private val ITEM_TAG = Regex("only item (\\d+) of \\d+'s values")

    private val enabledByEnv: Boolean
        get() = System.getenv("LACIA_VERIFY_FORMS")?.trim()?.lowercase() !in setOf("0", "false", "off")

    /** What one pass of the verifier did, for the caller's logging and tests. */
    data class Outcome(
        val actions: List<WireAction>,
        /** The verifier model was actually consulted about a save in this batch. */
        val engaged: Boolean,
        /** The save was refused and the batch rewritten. */
        val refused: Boolean,
        /** The verifier's reason, when it refused. */
        val what: String = "",
    )

    fun system(): String =
        "You verify one completed step of a phone automation. Be strict about the VALUES " +
            "(quantities, times, names, numbers), ignore cosmetic spacing and case, and know " +
            "that list content that is not part of the expected item is noise. Reply with " +
            "exactly one JSON object and nothing else."

    /**
     * Refusals recorded in notes. With [itemNumber] (1-based) only that item's refusals
     * count, so three refusals spent on item 2 do not exempt item 3 from verification.
     */
    fun refusalCount(notes: String, itemNumber: Int = -1): Int {
        var count = 0
        for (line in notes.lineSequence()) {
            if (!line.contains(MARKER)) continue
            if (itemNumber <= 0 || ITEM_TAG.find(line)?.groupValues?.get(1)?.toIntOrNull() == itemNumber) count++
        }
        return count
    }

    fun prompt(goal: String, item: PlanItem, screen: String, notes: String): String = buildString {
        append("Expected item name: \"").append(item.name.take(200)).append("\"\n")
        append("Expected form values, copied from the task's own goal text:\n")
        item.fields.forEach { (key, value) -> append("  ").append(key).append(": \"").append(value).append("\"\n") }
        if (notes.isNotBlank()) {
            // The on-device verifier reads the notes because the goal text can truncate a
            // long field (ingredients, directions); the note holds the full text then.
            append("\nThe agent's notes, which may hold the SOURCE text it read. If a note ")
                .append("shows a LONGER text for the same field than the list above, the list itself ")
                .append("is truncated and you must use the note's wording:\n")
                .append(notes.take(2_400)).append('\n')
        }
        append("\nCurrent form screen:\n").append(screen.take(2_400)).append('\n')
        append("\nQuestion: is every expected field filled with exactly this value, with no ")
        append("other item's values present? Reply with exactly one JSON object:\n")
        append("{\"ok\":true}\nor\n{\"ok\":false,\"what\":\"the field that is wrong and what it says\"}")
    }

    /**
     * The client advances its plan item only on a save the server marked verified, so a tap
     * on some unrelated "OK" or "Add" control cannot silently skip an item. The marker is an
     * optional response field (contract-compatible): old clients ignore it.
     */
    private fun markVerified(actions: List<WireAction>, saveIndex: Int): List<WireAction> =
        actions.mapIndexed { i, action ->
            if (i != saveIndex) action
            else WireAction(action.kind, LinkedHashMap(action.fields).apply { put("planVerified", true) })
        }

    /**
     * Rewrites the batch around a refused save: the save and everything after it collapse
     * into one corrective note. [ask] runs one verification completion and returns its reply
     * text; null on any failure, which fails open.
     */
    fun apply(
        actions: List<WireAction>,
        goal: String,
        notes: String,
        screen: String,
        plan: PlanItem?,
        enabled: Boolean = enabledByEnv,
        ask: (String) -> String?,
    ): List<WireAction> = evaluate(actions, goal, notes, screen, plan, enabled, ask).actions

    fun evaluate(
        actions: List<WireAction>,
        goal: String,
        notes: String,
        screen: String,
        plan: PlanItem?,
        enabled: Boolean = enabledByEnv,
        ask: (String) -> String?,
    ): Outcome {
        if (!enabled) return Outcome(actions, engaged = false, refused = false)
        if (plan == null || plan.index >= plan.total) return Outcome(actions, engaged = false, refused = false)
        if (!screen.contains("editable")) return Outcome(actions, engaged = false, refused = false)
        val saveIndex = actions.indexOfFirst { action ->
            if (action.kind != "tap" && action.kind != "click") return@indexOfFirst false
            val target = buildString {
                append(action.fields["element"] ?: "").append(' ').append(action.fields["text"] ?: "")
            }
            SAVEISH.containsMatchIn(target.trim())
        }
        if (saveIndex < 0) return Outcome(actions, engaged = false, refused = false)
        // Per-item budget: an item that was already refused three times is allowed through.
        // The save still closes the item out (planVerified) so the plan can advance, mirroring
        // the on-device loop's fail-open-and-move-on.
        if (refusalCount(notes, plan.index + 1) >= 3) {
            return Outcome(markVerified(actions, saveIndex), engaged = false, refused = false)
        }
        val reply = runCatching { ask(prompt(goal, plan, screen, notes)) }.getOrNull()
            ?: return Outcome(actions, engaged = true, refused = false)
        val verdict = reply.let { DoneVerifier.parseVerdict(it) }
            ?: return Outcome(actions, engaged = true, refused = false)
        if (verdict.ok) return Outcome(markVerified(actions, saveIndex), engaged = true, refused = false)
        val what = verdict.what.ifBlank { "a value does not match the plan" }.take(200)
        val text =
            "$MARKER — $what. Correct that field on this screen (only item ${plan.index + 1} " +
                "of ${plan.total}'s values), then save again."
        val fields = LinkedHashMap<String, Any?>()
        fields["kind"] = "note"
        fields["text"] = text
        fields["raw"] = org.json.JSONObject().put("action", "note").put("text", text).toString()
        return Outcome(
            actions.subList(0, saveIndex) + listOf(WireAction("note", fields)),
            engaged = true,
            refused = true,
            what = what,
        )
    }
}
