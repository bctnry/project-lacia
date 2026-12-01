package dev.lacia.core.wake

import android.content.Context
import kotlin.math.max

/**
 * Scores one utterance against the wake model, outside the always-on service.
 *
 * This exists so a phrase can be tried and measured without starting the microphone service and
 * reading logcat. It uses the same features, the same windowing and the same weights as
 * [TrainedHotwordDetector], so its answer is the answer the service would have reached.
 */
class WakePhraseScorer(context: Context, modelAsset: String = WakeModel.DEFAULT_ASSET) : AutoCloseable {

    private val model = WakeModel.fromAssets(context.applicationContext, modelAsset)
    private val logMel = LogMel()

    /** Best window probability over the utterance, the same rule the detector applies. */
    fun score(pcm: ShortArray): Float {
        if (pcm.size < LogMel.WIN_LENGTH) return 0f

        val features = logMel.compute(pcm)
        val frames = features.size / LogMel.N_MELS

        if (frames < LogMel.WINDOW_FRAMES) {
            return model.score(logMel.window(features, 0))
        }

        var best = 0f
        var start = 0
        while (start + LogMel.WINDOW_FRAMES <= frames) {
            best = max(best, model.score(logMel.window(features, start)))
            start += LogMel.WINDOW_STRIDE_FRAMES
        }
        return best
    }

    override fun close() = Unit
}
