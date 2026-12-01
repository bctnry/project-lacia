package dev.lacia.core.common

/**
 * Everything the app layer needs to know about one voice turn.
 *
 * Emitted by the pipeline, consumed by whatever is showing UI (the debug activity for now, the
 * real overlay later). Deliberately free of audio types so the UI never touches PCM.
 */
sealed interface PipelineEvent {

    /** The wake word fired. The mic is now open. */
    data object HotwordDetected : PipelineEvent

    /** A streaming ASR hypothesis. May be replaced by the next one. */
    data class Partial(val text: String) : PipelineEvent

    /** Final transcript for this turn. */
    data class Utterance(val text: String) : PipelineEvent

    /** What the assistant will say (or has started saying). */
    data class Reply(val text: String) : PipelineEvent

    /** Something went wrong. [cause] is for logs, [reason] is for humans. */
    data class Failed(val reason: String, val cause: Throwable? = null) : PipelineEvent

    /**
     * The turn is over. [summary] is the one-line latency record from [TurnTrace.flush], which
     * exists mainly so the debug screen can display it.
     *
     * [awaitingAnswer] is true when the assistant asked something — a yes/no question or a
     * free-form one — so the caller can keep listening instead of closing the session and making
     * the user say the wake word again to answer.
     */
    data class TurnFinished(
        val summary: String,
        val awaitingAnswer: Boolean = false,
    ) : PipelineEvent

    /** A follow-up window passed with nobody speaking. The session should close. */
    data object FollowUpExpired : PipelineEvent
}
