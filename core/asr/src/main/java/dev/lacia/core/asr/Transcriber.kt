package dev.lacia.core.asr

import kotlinx.coroutines.flow.Flow

/**
 * Turns PCM into text.
 *
 * Audio **in**, not "start recording and tell me later". This is deliberate: the PCM comes from
 * the one [dev.lacia.core.audio.AudioCapture] tap that VAD and barge-in also use. A transcriber
 * that opens its own microphone (`android.speech.SpeechRecognizer` does) cannot participate in
 * endpointing, echo cancellation or interruption, so it is not usable here.
 */
interface Transcriber {
    fun transcribe(pcm: Flow<ShortArray>): Flow<AsrEvent>

    /**
     * Loads whatever the implementation needs before the first turn (a model, a recogniser).
     *
     * Optional, but calling it at app start is worth it: loading a 182 MB encoder costs one to
     * two seconds, and paying that inside the first spoken command makes the assistant feel
     * broken exactly once.
     */
    suspend fun warmUp() = Unit
}

sealed interface AsrEvent {
    /** A hypothesis that may still change. Show it as it arrives; never act on it. */
    data class Partial(val text: String) : AsrEvent

    /** The transcript for this utterance. Act on this one. */
    data class Final(val text: String) : AsrEvent

    data class Error(val reason: String, val cause: Throwable? = null) : AsrEvent
}
