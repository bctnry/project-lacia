package dev.lacia.core.router

import dev.lacia.core.common.Phrases
import dev.lacia.skills.SkillContext
import dev.lacia.skills.UtterancePattern

/**
 * Per-conversation state.
 *
 * There are exactly two things a voice assistant must remember between turns: what it asked and
 * whether the user answered. Everything else can be rebuilt from the transcript. Holding more
 * state than this is how assistants end up doing something surprising three turns later.
 *
 * Deliberately not thread-safe: one conversation is driven by one session, and pretending
 * otherwise hides ordering bugs.
 */
class Conversation(
    private val router: Router,
    private val maxTurns: Int = 20,
) {

    data class Turn(val user: String, val outcome: String)

    private val turns = ArrayDeque<Turn>()
    private var pending: Outcome.Confirm? = null
    private var pendingAsk: Outcome.Ask? = null

    val awaitingConfirmation: Boolean get() = pending != null

    /** True when the last thing the assistant did was ask a free-form question. */
    val awaitingAnswer: Boolean get() = pendingAsk != null

    fun recentTurns(count: Int = 5): List<Turn> = turns.takeLast(count)

    /**
     * A fresh episode goal must not be consumed as the answer to a question an episode that
     * died before it left hanging: the benchmark's next launch cancels the previous task's
     * turn mid-ask, and the goal sent right after would otherwise be eaten by the stale ask
     * ("asked: Let me control the phone to…" replies).
     */
    fun resetPending() {
        pending = null
        pendingAsk = null
    }

    /**
     * History shaped for an LLM: real exchanges only. Outcomes that are placeholders rather than
     * something the assistant said ("(unhandled)", "(failed: ...)") are dropped, because feeding
     * them back teaches the model nothing useful.
     */
    fun historyMessages(limit: Int = 6): List<ChatMessage> =
        turns.takeLast(limit)
            .filterNot { it.outcome.startsWith("(") }
            .flatMap { turn ->
                listOf(
                    ChatMessage.user(turn.user),
                    ChatMessage.assistant(turn.outcome),
                )
            }

    fun transcript(): String = turns.joinToString("\n") { "user: ${it.user}\nassistant: ${it.outcome}" }

    fun clear() {
        turns.clear()
        pending = null
        pendingAsk = null
    }

    suspend fun say(utterance: String, ctx: SkillContext): Outcome {
        val normalised = UtterancePattern.normalise(utterance)

        val confirm = pending
        if (confirm != null) {
            pending = null
            when {
                isAffirmative(normalised) -> {
                    val outcome = runCatching { confirm.onConfirm() }.getOrElse { throwable ->
                        Outcome.Failed("that did not go through", throwable)
                    }
                    // Confirming a destructive request can lead to a skill question
                    // ("which event?"); that question must keep its pending state too.
                    if (outcome is Outcome.Ask) pendingAsk = outcome
                    if (outcome is Outcome.Confirm) pending = outcome
                    record(normalised, outcome)
                    return outcome
                }

                isNegative(normalised) -> {
                    val outcome = Outcome.Spoken(Phrases.forText(normalised).cancelled())
                    record(normalised, outcome)
                    return outcome
                }

                // Neither yes nor no: the user changed their mind and said something new.
                // Fall through and treat it as a fresh request rather than nagging.
            }
        }

        // A skill that asked a question gets the next utterance, whether or not it looks like a
        // command. "which app did you mean?" is answered with a name, not a sentence.
        val question = pendingAsk
        if (question != null) {
            pendingAsk = null
            // The original text, not the normalised form: an answer carrying an email address,
            // phone number or file name loses its punctuation if normalised.
            val answered = runCatching { question.onAnswer(utterance.trim()) }.getOrElse { throwable ->
                Outcome.Failed("that did not go through", throwable)
            }
            if (answered is Outcome.Ask) pendingAsk = answered
            if (answered is Outcome.Confirm) pending = answered
            record(normalised, answered)
            return answered
        }

        // The router matches on the normalised form itself; handing it the original sentence is
        // what keeps "agent_a.md" or "+13920741751" intact for the skill that acts on it.
        val outcome = router.handle(utterance, ctx, historyMessages())
        if (outcome is Outcome.Confirm) pending = outcome
        if (outcome is Outcome.Ask) pendingAsk = outcome
        record(normalised, outcome)
        return outcome
    }

    private fun record(utterance: String, outcome: Outcome) {
        turns.addLast(Turn(utterance, describe(outcome)))
        while (turns.size > maxTurns) turns.removeFirst()
    }

    private fun describe(outcome: Outcome): String = when (outcome) {
        is Outcome.Spoken -> outcome.text
        is Outcome.Silent -> "(silent)"
        is Outcome.Confirm -> "asked: ${outcome.prompt}"
        is Outcome.Ask -> "asked: ${outcome.prompt}"
        is Outcome.Unhandled -> "(unhandled)"
        is Outcome.Failed -> "(failed: ${outcome.reason})"
    }

    private companion object {
        private val AFFIRMATIVE = setOf(
            // English
            "yes", "yeah", "yep", "yup", "sure", "ok", "okay", "do it", "go ahead",
            "confirm", "please do", "yes please",
            // Mandarin
            "是", "是的", "对", "对的", "好", "好的", "行", "可以", "嗯", "确认", "没问题",
        )

        private val NEGATIVE = setOf(
            // English
            "no", "nope", "nah", "cancel", "stop", "never mind", "nevermind", "don't",
            // Mandarin
            "不", "不是", "不用", "不要", "取消", "算了", "别", "停",
        )

        fun isAffirmative(normalised: String): Boolean = matchesAny(normalised, AFFIRMATIVE)

        fun isNegative(normalised: String): Boolean = matchesAny(normalised, NEGATIVE)

        /**
         * English gets a prefix match because "yes please do that" should count as a yes. Chinese
         * has no word boundaries, so the same rule needs a length floor: 不 must not match 不知道.
         */
        fun matchesAny(normalised: String, phrases: Set<String>): Boolean =
            phrases.any { phrase ->
                when {
                    normalised == phrase -> true
                    normalised.startsWith("$phrase ") -> true
                    phrase.isCjkPhrase() && phrase.length >= 2 && normalised.startsWith(phrase) -> true
                    else -> false
                }
            }

        fun String.isCjkPhrase(): Boolean =
            any { it in '\u3400'..'\u4DBF' || it in '\u4E00'..'\u9FFF' }
    }
}
