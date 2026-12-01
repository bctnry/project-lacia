package dev.lacia.core.audio

import kotlin.math.sqrt

/**
 * Software automatic gain control that does not turn the room into speech.
 *
 * The recordings from this phone sit around −35 dBFS RMS, quiet enough that the recogniser loses
 * consonants. The first version simply lifted everything towards a target, and room noise came out
 * the other side loud enough to be transcribed as speech. This version tracks the noise floor and
 * only amplifies blocks that are clearly above it.
 *
 * Rules:
 *
 * - **Speech only.** A block is amplified when it is at least [noiseMultiple] times the tracked
 *   floor. Anything closer to the floor is treated as room sound and the gain relaxes towards 1.
 * - **No amplification of silence.** Below [silenceRms] the floor tracker runs and the gain decays.
 * - **Fast down, slow up.** A loud block reduces gain immediately; quiet speech recovers gradually.
 * - **Only upwards, capped at [maximumGain].** Speech is never attenuated, so the wake gate's
 *   envelope behaviour is unchanged.
 */
class AutomaticGain(
    private val targetRms: Double = 0.05,
    private val maximumGain: Double = 8.0,
    private val silenceRms: Double = 0.004,
    private val noiseMultiple: Double = 3.0,
    private val attack: Double = 0.6,
    private val release: Double = 0.05,
) {

    @Volatile
    var currentGain: Double = 1.0
        private set

    @Volatile
    var noiseFloor: Double = 0.002
        private set

    fun apply(block: ShortArray): ShortArray {
        if (block.isEmpty()) return block

        var sum = 0.0
        for (sample in block) sum += sample.toDouble() * sample
        val rms = sqrt(sum / block.size) / 32768.0

        // The floor falls quickly towards quieter material and rises very slowly, so a sentence
        // does not raise the bar so high that the next word is treated as noise.
        noiseFloor = if (rms < noiseFloor) {
            noiseFloor * 0.8 + rms * 0.2
        } else {
            noiseFloor * 0.999 + rms * 0.001
        }

        val speechThreshold = maxOf(silenceRms, noiseFloor * noiseMultiple)
        if (rms > speechThreshold) {
            val desired = (targetRms / rms).coerceIn(1.0, maximumGain)
            val factor = if (desired < currentGain) attack else release
            currentGain += (desired - currentGain) * factor
        } else {
            // Not speech: let the gain fall back rather than carrying a noise burst forward.
            currentGain += (1.0 - currentGain) * 0.04
        }

        if (currentGain <= 1.001) return block

        val output = ShortArray(block.size)
        for (index in block.indices) {
            val scaled = block[index] * currentGain
            output[index] = when {
                scaled > Short.MAX_VALUE -> Short.MAX_VALUE
                scaled < Short.MIN_VALUE -> Short.MIN_VALUE
                else -> scaled.toInt().toShort()
            }
        }
        return output
    }
}
