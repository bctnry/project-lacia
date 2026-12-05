package dev.lacia.skills

import android.content.Context
import dev.lacia.core.common.Phrases
import dev.lacia.core.common.TurnTrace

/**
 * One capability: a timer, the clock, a music transport, a call.
 *
 * Implement this once and get two things for free — the deterministic fast path (via
 * [patterns]) and the LLM tool-calling path (via [schema]). That is the whole reason the
 * interface is shaped this way: duplicating the two lists is how assistants end up with
 * commands the LLM can invoke but a human cannot, or the reverse.
 *
 * Add skills in this order: timer, alarm, clock, music, weather, call, note, app launch,
 * system toggles, then "what's on screen".
 */
interface Skill {

    /** Stable identifier. Used by LLM tool calls, so do not rename it casually. */
    val name: String

    /** How to phrase the utterance. Lowercase, no apostrophe handling needed. See [UtterancePattern]. */
    val patterns: List<UtterancePattern>

    /** What the model sees. Also what the app shows in a debug list of capabilities. */
    val schema: ToolSchema

    /** Destructive skills go through [SkillResult.Confirm] instead of acting immediately. */
    val destructive: Boolean get() = false

    /**
     * Whether the language model is offered this skill as a tool.
     *
     * `open_app` competes with `phone_use` for the same sentences, and a model given both picks the
     * narrow one: "open OneNote and write a note" became "open OneNote" and the second half was
     * dropped. Exact "open X" still reaches [SkillRegistry.fastMatch]; the model only needs the
     * general phone agent.
     */
    val exposeToLlm: Boolean get() = true

    /**
     * Best-effort arguments for a sentence the classifier assigned to this skill.
     *
     * The grammar extracts slots by matching a whole template. When the intent classifier picks a
     * skill instead, there is no template — only a sentence — and this is where the skill finds its
     * parameters in it. Return null when a required value is missing, so the caller can fall
     * through rather than run the skill with a guess.
     */
    suspend fun infer(utterance: String): Args? = null

    /** Exact template first, inference second. */
    suspend fun argumentsFor(utterance: String): Args? {
        patterns.firstNotNullOfOrNull { it.match(utterance) }?.let { return it }
        return infer(utterance)
    }

    suspend fun execute(args: Args, ctx: SkillContext): SkillResult
}

/**
 * Per-turn environment handed to a skill.
 *
 * [speak] exists because some skills need to talk *later* — a timer has to announce itself
 * after the turn that created it has already ended. Passing the turn's own speaker in keeps
 * that honest: if the session is gone, the speak call fails rather than silently doing nothing
 * in some other activity's context.
 */
class SkillContext(
    val appContext: Context,
    val speak: suspend (String) -> Unit,
    val trace: TurnTrace? = null,
    /**
     * The language of the current turn, chosen from the user's utterance. Skills must build every
     * user-facing string from this, never from a literal.
     */
    val phrases: Phrases = Phrases.english,
    /**
     * Asks the user one question and hands back what they said, or null when nobody answered.
     * The implementation speaks the question first, then opens the microphone for one utterance.
     *
     * Long skills need this to act like an assistant rather than a batch job: a screen agent in
     * the middle of a booking has decisions to put to the user (which room, which dates), and
     * the turn that started the task ended long before the question appeared. Defaults to a stub
     * for the contexts where listening makes no sense (debug routes against typed text), so a
     * skill with a question to ask degrades to "the user did not answer" instead of crashing.
     */
    val askUser: suspend (String) -> String? = { null },

    /**
     * What the user said into a task that was already working, or null where nobody is
     * listening for that. Written by the engine's ambient listener, drained by the long skill
     * at its step boundaries; see [UtteranceMailbox].
     */
    val utterances: UtteranceMailbox? = null,

    /**
     * The name of the voiceprint that matched this turn's utterance, or null when nobody is
     * enrolled or the turn ran without a microphone. Skills that change who the phone answers
     * to read this rather than re-opening the gate.
     */
    val speaker: String? = null,

    /**
     * Whether the voice that spoke this turn may act on the phone. True whenever no voiceprints
     * are enrolled (the gate is off); otherwise it is the matched voiceprint's grant, which the
     * owner manages in the wake-word screen.
     */
    val phoneControlAllowed: Boolean = true,

    /**
     * Captures one utterance's audio and hands back the raw PCM, or null when nobody spoke
     * within the answer window. Exists for the one skill that needs the actual voice rather
     * than its transcript — speaker enrollment; a stub where listening makes no sense (typed
     * debug turns), which surfaces as "nothing was heard" rather than a crash.
     */
    val recordUtterance: (suspend () -> List<ShortArray>?)? = null,
)

data class ToolParameter(
    /** JSON-schema style: "string", "integer", "number", "boolean". */
    val type: String,
    val description: String,
    val required: Boolean = true,
)

data class ToolSchema(
    val description: String,
    val parameters: List<Pair<String, ToolParameter>> = emptyList(),
) {
    /**
     * Rendered by hand rather than with a serialisation library, because this must also run in
     * plain JVM unit tests where `org.json` is not on the classpath.
     */
    fun toJson(propertyName: String = "arguments"): String {
        val properties = parameters.joinToString(",") { (name, parameter) ->
            "${quote(name)}:{\"type\":${quote(parameter.type)}," +
                "\"description\":${quote(parameter.description)}}"
        }
        val required = parameters.filter { it.second.required }.map { quote(it.first) }
        val requiredPart =
            if (required.isEmpty()) "" else ",\"required\":[${required.joinToString(",")}]"

        return "{\"name\":${quote(propertyName)},\"description\":${quote(description)}," +
            "\"parameters\":{\"type\":\"object\",\"properties\":{$properties}$requiredPart}}"
    }
}

private fun quote(value: String): String =
    '"' + value.replace("\\", "\\\\").replace("\"", "\\\"") + '"'
