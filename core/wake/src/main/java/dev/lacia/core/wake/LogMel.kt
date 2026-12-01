package dev.lacia.core.wake

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin

/**
 * Log-mel features for the wake-word model.
 *
 * This is a deliberate reimplementation of `training/wake-word/features.py`, not a library call:
 * the numbers fed to the network on the phone have to be the numbers it was trained on. Every
 * constant below matches the Python side, and `LogMelTest` compares both against the same wav.
 *
 * Shape on the way out: `frames * 40`, frame-major.
 */
class LogMel(
    private val sampleRate: Int = SAMPLE_RATE,
    private val nFft: Int = N_FFT,
    private val winLength: Int = WIN_LENGTH,
    private val hopLength: Int = HOP_LENGTH,
    private val nMels: Int = N_MELS,
    private val fmin: Double = FMIN,
    private val fmax: Double = FMAX,
) {
    private val bins = nFft / 2 + 1

    /** Periodic Hann, the same window torch builds with `periodic=True`. */
    private val hann = FloatArray(winLength) { index ->
        (0.5 - 0.5 * cos(2.0 * PI * index / winLength)).toFloat()
    }

    private val filters = FloatArray(nMels * bins)

    private val fft = Fft(nFft)
    private val real = FloatArray(nFft)
    private val imaginary = FloatArray(nFft)

    init {
        buildFilters()
    }

    fun frameCount(samples: Int): Int =
        if (samples < winLength) 1 else 1 + (samples - winLength) / hopLength

    /** `frames * nMels` log-mel values, frame-major. */
    fun compute(pcm: ShortArray): FloatArray {
        val frames = frameCount(pcm.size)
        val output = FloatArray(frames * nMels)

        for (frame in 0 until frames) {
            val offset = frame * hopLength
            java.util.Arrays.fill(real, 0f)
            java.util.Arrays.fill(imaginary, 0f)

            for (index in 0 until winLength) {
                val sample = if (offset + index < pcm.size) pcm[offset + index] / 32768f else 0f
                real[index] = sample * hann[index]
            }

            fft.transform(real, imaginary)

            for (mel in 0 until nMels) {
                var sum = 0f
                val base = mel * bins
                for (bin in 0 until bins) {
                    val power = real[bin] * real[bin] + imaginary[bin] * imaginary[bin]
                    sum += power * filters[base + bin]
                }
                output[frame * nMels + mel] = ln(sum + LOG_EPSILON.toFloat())
            }
        }

        return output
    }

    /**
     * One model input: `nMels * WINDOW_FRAMES`, mel-major, normalised over the window.
     *
     * The mean is subtracted and the standard deviation divided out because the same phrase is
     * spoken into the phone at every distance and volume; after this step the microphone gain
     * cancels and the network only sees shape.
     */
    fun window(features: FloatArray, startFrame: Int): FloatArray {
        val output = FloatArray(nMels * WINDOW_FRAMES)
        val values = DoubleArray(nMels * WINDOW_FRAMES)

        for (mel in 0 until nMels) {
            for (frame in 0 until WINDOW_FRAMES) {
                val sourceFrame = startFrame + frame
                val value = if (sourceFrame * nMels + mel < features.size) {
                    features[sourceFrame * nMels + mel]
                } else {
                    0f
                }
                values[mel * WINDOW_FRAMES + frame] = value.toDouble()
            }
        }

        val count = values.size.toDouble()
        val mean = values.sum() / count
        var variance = 0.0
        for (value in values) {
            val delta = value - mean
            variance += delta * delta
        }
        val standardDeviation = kotlin.math.sqrt(variance / count)

        for (index in values.indices) {
            output[index] = ((values[index] - mean) / (standardDeviation + 1e-5)).toFloat()
        }
        return output
    }

    private fun buildFilters() {
        val melPoints = DoubleArray(nMels + 2) { index ->
            hzToMel(fmin) + (hzToMel(fmax) - hzToMel(fmin)) * index / (nMels + 1)
        }
        val hzPoints = DoubleArray(melPoints.size) { index -> melToHz(melPoints[index]) }
        val centres = IntArray(hzPoints.size) { index ->
            floor((nFft + 1) * hzPoints[index] / sampleRate).toInt().coerceIn(0, nFft / 2)
        }

        for (mel in 0 until nMels) {
            var left = centres[mel]
            var centre = centres[mel + 1]
            var right = centres[mel + 2]
            if (centre == left) centre = (centre + 1).coerceAtMost(nFft / 2)
            if (right == centre) right = (right + 1).coerceAtMost(nFft / 2)

            for (bin in left until centre) {
                filters[mel * bins + bin] = ((bin - left).toFloat() / (centre - left))
            }
            for (bin in centre until right) {
                filters[mel * bins + bin] = ((right - bin).toFloat() / (right - centre))
            }
        }
    }

    private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)

    private fun melToHz(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

    /** Radix-2 complex FFT. The input is real, so the imaginary part starts at zero. */
    private class Fft(private val size: Int) {
        private val levels = Integer.numberOfTrailingZeros(size)
        private val cosTable = FloatArray(size / 2) { (cos(2.0 * PI * it / size)).toFloat() }
        private val sinTable = FloatArray(size / 2) { (sin(2.0 * PI * it / size)).toFloat() }
        private val order = IntArray(size) { Integer.reverse(it) ushr (32 - levels) }

        fun transform(real: FloatArray, imaginary: FloatArray) {
            for (index in 0 until size) {
                val target = order[index]
                if (target > index) {
                    var swap = real[index]
                    real[index] = real[target]
                    real[target] = swap

                    swap = imaginary[index]
                    imaginary[index] = imaginary[target]
                    imaginary[target] = swap
                }
            }

            var span = 2
            while (span <= size) {
                val half = span / 2
                val step = size / span
                var start = 0
                while (start < size) {
                    var angle = 0
                    for (index in start until start + half) {
                        val other = index + half
                        val cosine = cosTable[angle]
                        val sine = sinTable[angle]

                        val tReal = real[other] * cosine + imaginary[other] * sine
                        val tImaginary = imaginary[other] * cosine - real[other] * sine

                        real[other] = real[index] - tReal
                        imaginary[other] = imaginary[index] - tImaginary
                        real[index] += tReal
                        imaginary[index] += tImaginary
                        angle += step
                    }
                    start += span
                }
                span *= 2
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val N_FFT = 512
        const val WIN_LENGTH = 400
        const val HOP_LENGTH = 160
        const val N_MELS = 40
        const val FMIN = 20.0
        const val FMAX = 7_600.0

        /** 1.0 s at a 10 ms hop: `1 + (16000 - 400) / 160`. */
        const val WINDOW_FRAMES = 98

        /** Frames advanced between two model evaluations, 100 ms. */
        const val WINDOW_STRIDE_FRAMES = 10

        private const val LOG_EPSILON = 1e-6
    }
}
