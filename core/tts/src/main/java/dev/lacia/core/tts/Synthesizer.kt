package dev.lacia.core.tts

/**
 * Speaks text.
 *
 * [speak] suspends until the utterance has finished playing, which is what makes "say this, then
 * listen again" a two-line coroutine instead of a callback tangle. [stop] must be callable from
 * another thread at any time — that is the hook barge-in uses when the user talks over the
 * assistant.
 */
interface Synthesizer {
    /**
     * Binds the engine before the first reply needs it. Cold-starting a speech engine costs one to
     * two seconds on Android; paying that while the user waits for an answer makes the assistant
     * feel broken even when it is only slow.
     */
    suspend fun warmUp() = Unit

    suspend fun speak(text: String)

    fun stop()

    fun release()
}
