package dev.lacia.core.audio

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Voice activity detector that adapts to the room.
 *
 * A fixed amplitude threshold has one failure mode that matters: it is calibrated for one
 * microphone, one room and one speaking volume. Speak softly, hold the phone further away, or sit
 * in a room with a fan, and the threshold is either too high (speech never registers) or too low
 * (the fan registers). Both produce the same user-visible result: the assistant answers "nothing
 * was recognised", or truncates the sentence at the first quiet syllable.
 *
 * How it avoids that:
 *
 * - **Noise floor tracking.** While no speech is detected, the estimate of the room's level drifts
 *   towards the current frame. A fan raises the floor, a quiet room lowers it.
 * - **Two thresholds.** Speech *starts* when the level exceeds three times the floor. It
 *   *continues* until the level falls below 1.6 times the floor. The gap between them is
 *   hysteresis: a syllable that dips between words does not end the utterance, so "hi how are you"
 *   survives the pause after "how".
 * - **Absolute floors.** The ratios are clamped by minimum values so that a digitally silent room
 *   does not make the detector fire on a single hot sample.
 *
 * The constants are deliberately conservative on the "keep listening" side. Ending an utterance
 * early costs the user a repeated sentence; listening 300 ms too long costs nothing perceptible.
 */
class AdaptiveVad(
    /** Multiplier over the noise floor required to *start* an utterance. */
    private val startFloorMultiple: Double = 3.0,
    /** Multiplier over the noise floor below which an utterance is considered finished. */
    private val continueFloorMultiple: Double = 1.6,
    /** Start threshold never goes below this, in 16-bit sample units. */
    private val minStartRms: Double = 220.0,
    /** Continue threshold never goes below this. */
    private val minContinueRms: Double = 110.0,
    /** Per-frame drift of the noise estimate while not speaking. 0.02 converges in ~50 frames. */
    private val floorAdaptRate: Double = 0.02,
) : VoiceActivityDetector {

    private var noiseFloor: Double = 40.0
    private var speaking: Boolean = false

    var currentFloor: Double = 40.0
        private set

    override fun isSpeech(frame: ShortArray): Boolean {
        if (frame.isEmpty()) return false
        val level = rms(frame)

        if (speaking) {
            val continueAt = max(minContinueRms, noiseFloor * continueFloorMultiple)
            if (level < continueAt) {
                speaking = false
                adapt(level)
            }
        } else {
            val startAt = max(minStartRms, noiseFloor * startFloorMultiple)
            if (level >= startAt) {
                speaking = true
            } else {
                adapt(level)
            }
        }

        currentFloor = noiseFloor
        return speaking
    }

    override fun reset() {
        // Deliberately keeps the learned floor: the room did not change between turns, and
        // re-learning it every utterance would make the first second of each turn unreliable.
        speaking = false
    }

    private fun adapt(level: Double) {
        noiseFloor += (level - noiseFloor) * floorAdaptRate
        if (noiseFloor < 1.0) noiseFloor = 1.0
    }

    private fun rms(frame: ShortArray): Double {
        var sumSquares = 0.0
        for (sample in frame) {
            val value = sample.toDouble()
            sumSquares += value * value
        }
        return sqrt(sumSquares / frame.size)
    }
}
