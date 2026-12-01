package dev.lacia.core.asr

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow

/**
 * Returns scripted text regardless of what was actually said.
 *
 * This is what makes the scaffold runnable on day one. It exercises VAD, routing, skills, TTS
 * and the latency trace without any model on disk, which means the integration bugs (audio
 * session, coroutine scope, session lifecycle) surface separately from the model bugs.
 *
 * Replace with [SherpaOnnxTranscriber] before believing any latency number.
 */
class MockTranscriber(
    private val script: List<String> = listOf(
        "set a timer for five minutes",
        "what time is it",
    ),
) : Transcriber {

    private var turn = 0

    override fun transcribe(pcm: Flow<ShortArray>): Flow<AsrEvent> = flow {
        // Drained rather than ignored: the caller's buffered PCM flow is finite, but keeping the
        // consume step explicit means a real transcriber and this one behave the same way.
        var samples = 0L
        pcm.collect { samples += it.size }

        if (samples == 0L) {
            emit(AsrEvent.Error("no audio reached the transcriber"))
            return@flow
        }

        val line = script[turn % script.size]
        turn++

        // Emit a partial too, so the UI path for streaming hypotheses is exercised.
        val partial = line.split(' ').take(2).joinToString(" ")
        emit(AsrEvent.Partial(partial))
        emit(AsrEvent.Final(line))
    }
}
