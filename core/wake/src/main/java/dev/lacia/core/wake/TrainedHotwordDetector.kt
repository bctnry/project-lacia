package dev.lacia.core.wake

import android.content.Context
import android.util.Log
import dev.lacia.core.audio.VoiceActivityDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/**
 * Always-on wake word, in two stages, with a network trained for one phrase.
 *
 * Stage one is the voice-activity detector: a few arithmetic operations per 20 ms frame, always
 * running, cheap enough to leave on. Stage two only runs when somebody has actually spoken: the
 * finished utterance becomes log-mel features, the network scores every second of it, and the best
 * window decides.
 *
 * Why a trained model rather than the recogniser's transcript: the recogniser is a general English
 * model, and "Lacia" is not a word it knows. It hears "Hy Russia" and "Hylash" depending on the
 * speaker. That is not a bug to tune around; a name the model has never seen has no correct
 * spelling to produce. The dedicated model was trained on the phrase, so its answer is a score,
 * not a guess at spelling.
 *
 * Why the gate is kept: scoring every second of every day would burn battery for nothing. The gate
 * costs almost nothing and only wakes the network when there is speech to judge.
 *
 * The honest ceiling: this is one speaker-agnostic model trained on synthetic voices. Measured on
 * unseen voices it catches about three attempts in four at the shipped threshold, and it will be
 * weakest in a noisy room or at a distance. Adding recordings of the actual speaker is the
 * cheapest improvement there is; see `training/wake-word`. The score of every segmented utterance
 * is logged, so the threshold can be raised against real conditions rather than guessed.
 */
class TrainedHotwordDetector(
    context: Context,
    private val vad: VoiceActivityDetector,
    override val keyphrase: String = DEFAULT_PHRASE,
    private val threshold: Float = DEFAULT_THRESHOLD,
    private val endpointSilenceMs: Long = 700,
    private val maxUtteranceMs: Long = 5_000,
    private val modelAsset: String = WakeModel.DEFAULT_ASSET,
) : HotwordDetector {

    private val appContext = context.applicationContext
    private val logMel = LogMel()
    private var model: WakeModel? = null
    private val modelLock = Any()

    override fun attach(audio: Flow<ShortArray>): Flow<HotwordHit> = flow {
        val network = ensureModel()
        vad.reset()

        val buffer = ArrayList<ShortArray>()
        // Audio from just before the gate opened. The detector starts on energy, and the first
        // sound of a word is often its quietest — the "l" in "lacia" is exactly that. Without this
        // the segment can begin at the vowel and the name arrives headless.
        val preRoll = ArrayDeque<ShortArray>()
        var preRollMs = 0L
        var started = false
        var silenceMs = 0L
        var utteranceMs = 0L
        var elapsedMs = 0L

        audio.collect { block ->
            val blockMs = block.size * 1000L / LogMel.SAMPLE_RATE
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
                        preRollMs -= preRoll.removeFirst().size * 1000L / LogMel.SAMPLE_RATE
                    }
                }
                return@collect
            }

            buffer += block
            utteranceMs += blockMs
            if (vad.isSpeech(block)) silenceMs = 0 else silenceMs += blockMs

            if (silenceMs < endpointSilenceMs && utteranceMs < maxUtteranceMs) return@collect

            started = false
            silenceMs = 0
            val segment = buffer.toShortArray()
            buffer.clear()

            val score = scoreSegment(network, segment)
            Log.d(TAG, "segment ${segment.size * 1000L / LogMel.SAMPLE_RATE} ms, score $score")
            if (score >= threshold) {
                emit(HotwordHit(keyphrase = keyphrase, confidence = score, atMs = elapsedMs))
            }
        }

        // A stream can end with an utterance still open; judge it instead of dropping it.
        if (started && buffer.isNotEmpty()) {
            val score = scoreSegment(network, buffer.toShortArray())
            Log.d(TAG, "final segment, score $score")
            if (score >= threshold) {
                emit(HotwordHit(keyphrase = keyphrase, confidence = score, atMs = elapsedMs))
            }
        }
    }.flowOn(Dispatchers.Default)

    override fun release() {
        synchronized(modelLock) {
            model = null
        }
    }

    /** Highest score over the 1 s windows of one utterance, 100 ms apart, as on the training side. */
    fun scoreSegment(network: WakeModel, segment: ShortArray): Float {
        if (segment.size < LogMel.WIN_LENGTH) return 0f

        val features = logMel.compute(segment)
        val frames = features.size / LogMel.N_MELS

        // A word said by itself can produce a segment shorter than one window. `LogMel.window`
        // pads past the end with zeros, so the single window at the start is the right answer; the
        // loop below would otherwise never run and the whole utterance would score zero.
        if (frames < LogMel.WINDOW_FRAMES) {
            return network.score(logMel.window(features, 0))
        }

        var best = 0f
        var start = 0
        while (start + LogMel.WINDOW_FRAMES <= frames) {
            best = maxOf(best, network.score(logMel.window(features, start)))
            start += LogMel.WINDOW_STRIDE_FRAMES
        }
        return best
    }

    private fun ensureModel(): WakeModel {
        synchronized(modelLock) {
            model?.let { return it }
            val loaded = WakeModel.fromAssets(appContext, modelAsset)
            model = loaded
            return loaded
        }
    }

    private fun List<ShortArray>.toShortArray(): ShortArray {
        val total = sumOf { it.size }
        val output = ShortArray(total)
        var offset = 0
        for (block in this) {
            block.copyInto(output, offset)
            offset += block.size
        }
        return output
    }

    companion object {
        private const val TAG = "Lacia.Wake"

        /** The phrase the shipped model was trained on; see `training/wake-word`. */
        const val DEFAULT_PHRASE = "hey lacia"

        /**
         * Chosen from the validation sweep in `training/wake-word/train.py`: at 0.90 the model had
         * no false accepts across 2.71 hours of held-out speech, and detected four attempts in five
         * from a voice it had not heard. At 0.80 recall rises to 0.93 but false accepts rise to
         * nearly four per hour, which is the wrong trade for an always-on listener.
         */
        const val DEFAULT_THRESHOLD = 0.90f

        /**
         * How much audio before the gate opens is kept. 300 ms covers a slow "h" or the quiet
         * onset of "lacia" without carrying a previous sentence into the window.
         */
        private const val PRE_ROLL_MS = 300L
    }
}
