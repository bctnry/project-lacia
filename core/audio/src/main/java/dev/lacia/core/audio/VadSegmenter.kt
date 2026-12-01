package dev.lacia.core.audio

import dev.lacia.core.common.TurnTrace
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile

/**
 * Cuts one utterance out of a continuous microphone stream.
 *
 * Three behaviours that each look trivial and each cause bugs if wrong:
 *
 * - **Pre-roll.** Speech onset is detected late by definition (a VAD needs a frame or two of
 *   evidence), so the segmenter keeps the previous [preRollMs] of audio and prepends it. Without
 *   this the first syllable of every command is clipped, and "set a timer" becomes "a timer".
 * - **Endpoint tail.** We stop after [endpointSilenceMs] of silence, not on the first non-speech
 *   frame. Shorter feels snappy but chops anyone who pauses to think.
 * - **Hard ceiling.** [maxUtteranceMs] stops a stuck mic from buffering forever.
 *
 * Only one source of endpointing is allowed in the pipeline. Running this *and* ASR-internal
 * endpoint detection produces cut-off sentences that are miserable to debug.
 */
class VadSegmenter(
    private val vad: VoiceActivityDetector,
    private val preRollMs: Long = 500,
    private val endpointSilenceMs: Long = 900,
    private val maxUtteranceMs: Long = 20_000,
) {

    data class Segment(
        val pcm: List<ShortArray>,
        val speechStartMs: Long,
        val speechEndMs: Long,
    )

    /**
     * Consumes [blocks] until an utterance ends, then returns it. Returns null if the stream
     * ends without any speech.
     *
     * Blocks the caller for as long as the user keeps talking — this is a suspend function on
     * purpose, because pretending it is not is how you end up with a mic that never closes.
     */
    suspend fun collect(
        blocks: Flow<ShortArray>,
        blockDurationMs: Long,
        trace: TurnTrace? = null,
        noSpeechTimeoutMs: Long? = null,
    ): Segment? {
        vad.reset()

        val preRollBlocks = (preRollMs / blockDurationMs).toInt().coerceAtLeast(1)
        val endpointBlocks = (endpointSilenceMs / blockDurationMs).toInt().coerceAtLeast(1)
        val maxBlocks = (maxUtteranceMs / blockDurationMs).toInt().coerceAtLeast(1)

        val preRoll = ArrayDeque<ShortArray>()
        val collected = ArrayList<ShortArray>()
        var started = false
        var silenceRun = 0
        var elapsedMs = 0L
        var speechStartMs = 0L
        var finished = false

        blocks.takeWhile { block ->
            if (finished) return@takeWhile false
            elapsedMs += blockDurationMs

            if (!started) {
                if (noSpeechTimeoutMs != null && elapsedMs > noSpeechTimeoutMs) {
                    // A conversation that nobody continues: stop waiting rather than holding the
                    // microphone open for the next hour.
                    return@takeWhile false
                }
                preRoll.addLast(block)
                while (preRoll.size > preRollBlocks) preRoll.removeFirst()
                if (vad.isSpeech(block)) {
                    started = true
                    speechStartMs = elapsedMs
                    trace?.mark("speech_start")
                    collected.addAll(preRoll)
                    preRoll.clear()
                    silenceRun = 0
                }
            } else {
                collected += block
                if (vad.isSpeech(block)) silenceRun = 0 else silenceRun++
                if (silenceRun >= endpointBlocks || collected.size >= maxBlocks) {
                    finished = true
                    trace?.mark("endpoint")
                }
            }
            !finished
        }.collect { }

        if (!started) return null

        // The trailing silence is kept rather than trimmed. It costs nothing to hand it to the
        // recogniser, and trimming it was silently shortening utterances: the trim removed the
        // same 600-900 ms the endpointer had just waited out, which is exactly the margin a
        // streaming decoder needs to flush its last chunk.

        return Segment(
            pcm = collected,
            speechStartMs = speechStartMs,
            speechEndMs = elapsedMs,
        )
    }
}
