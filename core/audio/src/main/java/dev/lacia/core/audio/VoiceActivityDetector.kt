package dev.lacia.core.audio

import kotlin.math.sqrt

/**
 * Frame-level speech/non-speech decision.
 *
 * Kept as an interface with exactly one question — "is this frame speech?" — because the whole
 * point is to be able to swap the implementation without touching the segmenter. The intended
 * production implementation is Silero VAD (ONNX, ~1 MB, runs on 512-sample frames); the energy
 * version below is a placeholder that exists so the pipeline can be exercised before you have
 * a model on disk.
 */
interface VoiceActivityDetector {
    /** [frame] is 16-bit mono PCM at 16 kHz. */
    fun isSpeech(frame: ShortArray): Boolean

    fun reset()
}

/**
 * Root-mean-square threshold detector.
 *
 * Honest description: this is not a VAD, it is a volume meter. It fires on any sustained sound
 * above [thresholdRms] — a door, a fan on a hot day, a TV. It will cut sentences at quiet
 * syllables and it will keep listening to background noise. It is here to prove the plumbing
 * works and should be replaced by Silero VAD before any of this is shown to a person.
 *
 * Threshold is in the 16-bit sample domain, so the useful range is roughly 300 (quiet room)
 * to 3000 (loud). Tune on the target device, not in a quiet office.
 */
class EnergyVad(
    private val thresholdRms: Double = 700.0,
) : VoiceActivityDetector {

    override fun isSpeech(frame: ShortArray): Boolean {
        if (frame.isEmpty()) return false
        var sumSquares = 0.0
        for (sample in frame) {
            val value = sample.toDouble()
            sumSquares += value * value
        }
        return sqrt(sumSquares / frame.size) >= thresholdRms
    }

    override fun reset() = Unit
}
