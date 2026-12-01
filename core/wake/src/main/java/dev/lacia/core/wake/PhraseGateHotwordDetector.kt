package dev.lacia.core.wake

import dev.lacia.core.asr.AsrEvent
import dev.lacia.core.asr.Transcriber
import dev.lacia.core.audio.VoiceActivityDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * Wake word that is a string rather than a trained network.
 *
 * Stage one is the voice-activity detector: a few arithmetic operations per 20 ms frame, always
 * on. Stage two runs only when somebody has spoken: the buffered utterance goes through the same
 * on-device recogniser that handles commands, and the transcript is compared against the phrases
 * the user enrolled with [PhraseMatcher].
 *
 * Why this exists next to [TrainedHotwordDetector]: the trained detector is a network and a
 * network listens for one phrase, so any other phrase means retraining. This one has no phrase of
 * its own — the phrase is text, and the same recogniser handles Mandarin, English, Cantonese,
 * Japanese and Korean without a second model. That is what makes a user-chosen wake phrase work in
 * more than one language.
 *
 * The price, measured on this phone: the recogniser costs about a second of CPU for a two-second
 * utterance at 16 kHz, and its model is 240 MB of resident memory while the service runs. That is
 * paid whenever somebody speaks and never while the room is quiet. The trained detector costs
 * nothing comparable, which is why the built-in phrase keeps using it.
 */
class PhraseGateHotwordDetector(
    phrases: List<String>,
    private val transcriber: Transcriber,
    private val vad: VoiceActivityDetector,
    private val tolerance: Int = PhraseMatcher.toleranceFor(phrases.firstOrNull().orEmpty()),
    private val endpointSilenceMs: Long = 700,
    private val maxUtteranceMs: Long = 6_000,
) : HotwordDetector {

    private val variants = phrases.map { it.trim() }.filter { it.isNotEmpty() }

    override val keyphrase: String = variants.firstOrNull().orEmpty()

    override fun attach(audio: Flow<ShortArray>): Flow<HotwordHit> = flow {
        vad.reset()

        val buffer = ArrayList<ShortArray>()
        // Audio from just before the gate opened. A wake phrase is often its quietest at the
        // start — the "h" of "hey" — and the detector opens on energy, so without this the
        // segment can begin after the first phoneme and the recogniser then misses the word.
        val preRoll = ArrayDeque<ShortArray>()
        var preRollMs = 0L
        var started = false
        var silenceMs = 0L
        var utteranceMs = 0L
        var elapsedMs = 0L

        audio.collect { block ->
            val blockMs = block.size * 1000L / SAMPLE_RATE
            elapsedMs += blockMs

            if (!started) {
                if (vad.isSpeech(block)) {
                    started = true
                    silenceMs = 0
                    utteranceMs = blockMs
                    buffer.clear()
                    buffer += preRoll
                    buffer += block
                    preRoll.clear()
                    preRollMs = 0
                } else {
                    preRoll += block
                    preRollMs += blockMs
                    while (preRollMs > PRE_ROLL_MS) {
                        preRollMs -= preRoll.removeFirst().size * 1000L / SAMPLE_RATE
                    }
                }
                return@collect
            }

            buffer += block
            utteranceMs += blockMs
            if (vad.isSpeech(block)) silenceMs = 0 else silenceMs += blockMs

            val finished = silenceMs >= endpointSilenceMs || utteranceMs >= maxUtteranceMs
            if (!finished) return@collect

            started = false
            silenceMs = 0
            val pcm = buffer.toList()
            buffer.clear()

            judge(pcm, elapsedMs)?.let { emit(it) }
        }

        // The stream can end while an utterance is still open (a file probe, or the microphone
        // being taken away). Flush it instead of dropping what was heard.
        if (started && buffer.isNotEmpty()) {
            val pcm = buffer.toList()
            buffer.clear()
            started = false
            judge(pcm, elapsedMs)?.let { emit(it) }
        }
    }.flowOn(Dispatchers.Default)

    override fun release() = Unit

    private suspend fun judge(pcm: List<ShortArray>, atMs: Long): HotwordHit? {
        val durationMs = pcm.sumOf { it.size } * 1000L / SAMPLE_RATE
        // A cough or a door is not worth a second of recogniser time.
        if (durationMs < MIN_UTTERANCE_MS) return null

        val transcript = transcribe(pcm)
        if (transcript.isEmpty()) return null

        val distance = PhraseMatcher.closestDistance(transcript, variants)
        android.util.Log.d(
            TAG,
            "segment ${durationMs} ms: '$transcript', distance ${if (distance == PhraseMatcher.NO_MATCH) "none" else distance}",
        )

        if (distance > tolerance) return null
        return HotwordHit(
            keyphrase = keyphrase,
            // Not a model probability: zero means the recogniser wrote exactly what it wrote
            // during enrollment, one means a single similar word was heard differently.
            confidence = if (distance == 0) 1f else 0.75f,
            atMs = atMs,
        )
    }

    private suspend fun transcribe(pcm: List<ShortArray>): String {
        val text = StringBuilder()
        runCatching {
            transcriber.transcribe(pcm.asFlow()).collect { event ->
                if (event is AsrEvent.Final) text.append(event.text)
            }
        }.onFailure {
            android.util.Log.e(TAG, "transcription failed", it)
        }
        return text.toString().trim()
    }

    private companion object {
        const val TAG = "Lacia.Wake"
        const val SAMPLE_RATE = 16_000

        const val PRE_ROLL_MS = 300L
        const val MIN_UTTERANCE_MS = 250L
    }
}
