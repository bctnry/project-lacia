package dev.lacia.skills

/**
 * Arguments for a skill, produced either by the grammar fast path or by an LLM tool call.
 *
 * Kept deliberately loose (`Any?` in, typed getters out) because the two producers disagree
 * about types: a regex match gives you strings, a JSON tool call gives you numbers. The getters
 * are the only place that difference exists.
 *
 * [utterance] is the normalised sentence that produced these arguments. Skills mostly ignore
 * it; it is there for disambiguation (one skill answering both "what time is it" and "what day
 * is it") and for debugging.
 */
class Args(
    private val values: Map<String, Any?>,
    val utterance: String = "",
) {

    /**
     * The same arguments with the sentence that produced them attached.
     *
     * The parser sets [utterance] for grammar matches, but a tool call arrives as bare JSON. The
     * router re-attaches the sentence before execution, which is what lets one skill answer
     * "what time is it" and "what's the date" without splitting into two tools.
     */
    fun withUtterance(text: String): Args = Args(values, text)

    fun text(name: String): String? = values[name] as? String

    fun number(name: String): Double? = (values[name] as? Number)?.toDouble()

    fun durationMs(name: String): Long? = (values[name] as? Number)?.toLong()

    fun raw(name: String): Any? = values[name]

    val keys: Set<String> get() = values.keys

    override fun toString(): String = "Args($values, utterance='$utterance')"
}

/**
 * What a skill hands back.
 *
 * There is no "partially succeeded" case on purpose. Voice has no place to show a warning
 * banner, so a skill either has something to say, has nothing to say, needs a yes/no, or failed.
 */
sealed interface SkillResult {

    /** Say this out loud. The text is what the user hears, so write it like speech. */
    data class Spoken(val text: String) : SkillResult

    /** Done, and the user does not need to hear about it. */
    data class Silent(val detail: String = "") : SkillResult

    /**
     * Ask before doing something destructive. [onConfirm] runs only after an affirmative
     * answer, so the action itself must not be performed when constructing this value.
     */
    data class Confirm(
        val prompt: String,
        val onConfirm: suspend () -> SkillResult,
    ) : SkillResult

    /**
     * Needs a free-form answer before it can act: "which app did you mean?", "which of these two?".
     *
     * [onAnswer] receives the next utterance (trimmed, punctuation preserved). It may return another [Ask] —
     * that is how a conversation asks twice — or act on the answer. Distinct from [Confirm],
     * which is a yes/no gate.
     */
    data class Ask(
        val prompt: String,
        val onAnswer: suspend (String) -> SkillResult,
    ) : SkillResult

    /**
     * The grammar matched, but this sentence is not this skill's job.
     *
     * "Open the camera and take a photo" fits the `open {app}` template, with the app slot
     * swallowing the second clause. Returning this sends the turn back through the classifier and
     * the model instead of silently doing half of it.
     */
    data object NotMine : SkillResult

    /** Something is wrong. [reason] is spoken to the user unless you choose to suppress it. */
    data class Failed(val reason: String) : SkillResult
}
