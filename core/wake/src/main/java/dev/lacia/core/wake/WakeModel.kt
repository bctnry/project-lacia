package dev.lacia.core.wake

import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The trained wake-word network, evaluated in Kotlin.
 *
 * The model is four convolutional blocks and a linear layer, about 700 000 multiply-adds for one
 * second of audio — small enough that a hand-written forward pass on the phone is simpler than a
 * 20 MB inference runtime, and it avoids the native-library clash with the speech recogniser,
 * which bundles its own copy of the same runtime.
 *
 * Batch normalisation is folded into the convolution weights at export time, so the runtime sees
 * only `conv -> bias -> relu`. `training/wake-word/train.py` writes the file; the layout is listed
 * in `export_weights`.
 *
 * The model answers one question about one window: how much does this look like the wake phrase?
 * It has no vocabulary and does not decode text, which is the point — a general recogniser maps a
 * name it has never seen onto the closest English words.
 */
class WakeModel(weights: ByteArray) {

    private class Tensor(val values: FloatArray)

    private val stemWeight: FloatArray
    private val stemBias: FloatArray
    private val blocks: List<Block>
    private val headWeight: FloatArray
    private val headBias: FloatArray

    init {
        val tensors = parse(weights)
        var index = 0

        stemWeight = tensors[index++].values
        stemBias = tensors[index++].values

        val parsed = ArrayList<Block>(BLOCK_COUNT)
        repeat(BLOCK_COUNT) {
            val depthWeight = tensors[index++].values
            val depthBias = tensors[index++].values
            val pointWeight = tensors[index++].values
            val pointBias = tensors[index++].values
            parsed += Block(depthWeight, depthBias, pointWeight, pointBias)
        }
        blocks = parsed

        headWeight = tensors[index++].values
        headBias = tensors[index++].values

        require(index == tensors.size) { "unexpected tensor count ${tensors.size}" }
        require(stemWeight.size == CHANNELS * 9) { "stem weight is ${stemWeight.size}" }
        require(headWeight.size == 2 * CHANNELS) { "head weight is ${headWeight.size}" }
    }

    /** Probability that a single 1 s window contains the phrase. */
    fun score(window: FloatArray): Float {
        require(window.size == LogMel.N_MELS * LogMel.WINDOW_FRAMES) {
            "expected ${LogMel.N_MELS * LogMel.WINDOW_FRAMES} values, got ${window.size}"
        }

        var channels = 1
        var height = LogMel.N_MELS
        var width = LogMel.WINDOW_FRAMES
        var features = window

        // stem: 1 -> CHANNELS, stride 2
        var next = conv(features, channels, height, width, stemWeight, stemBias, CHANNELS, depthwise = false)
        features = next.values
        channels = CHANNELS
        height = next.height
        width = next.width

        for (block in blocks) {
            next = conv(features, channels, height, width, block.depthWeight, block.depthBias, channels, depthwise = true)
            features = next.values
            height = next.height
            width = next.width

            next = pointwise(features, channels, height, width, block.pointWeight, block.pointBias)
            features = next.values
            height = next.height
            width = next.width
        }

        // Global average pool, then the classifier.
        val pooled = FloatArray(channels)
        val area = height * width
        for (channel in 0 until channels) {
            var sum = 0f
            val base = channel * area
            for (index in 0 until area) sum += features[base + index]
            pooled[channel] = sum / area
        }

        val logits = FloatArray(2)
        for (label in 0 until 2) {
            var sum = headBias[label]
            val base = label * channels
            for (channel in 0 until channels) sum += pooled[channel] * headWeight[base + channel]
            logits[label] = sum
        }

        return softmax(logits)
    }

    private class Buffer(val values: FloatArray, val height: Int, val width: Int)

    /** 1x1 convolution over every channel, then bias and ReLU. */
    private fun pointwise(
        input: FloatArray,
        channels: Int,
        height: Int,
        width: Int,
        weight: FloatArray,
        bias: FloatArray,
    ): Buffer {
        val area = height * width
        val output = FloatArray(channels * area)

        for (outChannel in 0 until channels) {
            val outBase = outChannel * area
            val weightBase = outChannel * channels
            for (position in 0 until area) {
                var sum = bias[outChannel]
                for (inChannel in 0 until channels) {
                    sum += input[inChannel * area + position] * weight[weightBase + inChannel]
                }
                output[outBase + position] = if (sum > 0f) sum else 0f
            }
        }
        return Buffer(output, height, width)
    }

    /**
     * 3x3 convolution with a stride of 2 and one pixel of zero padding, then bias and ReLU.
     *
     * Depthwise convolutions run one filter per channel; pointwise ones connect every input
     * channel to every output channel. Both are written out rather than routed through a generic
     * im2col because the shapes are tiny and the loops are the whole cost.
     */
    private fun conv(
        input: FloatArray,
        inputChannels: Int,
        inputHeight: Int,
        inputWidth: Int,
        weight: FloatArray,
        bias: FloatArray,
        outputChannels: Int,
        depthwise: Boolean,
    ): Buffer {
        val outputHeight = (inputHeight + 2 - KERNEL) / STRIDE + 1
        val outputWidth = (inputWidth + 2 - KERNEL) / STRIDE + 1
        val output = FloatArray(outputChannels * outputHeight * outputWidth)

        for (outChannel in 0 until outputChannels) {
            val outBase = outChannel * outputHeight * outputWidth
            val biasValue = bias[outChannel]

            for (outY in 0 until outputHeight) {
                for (outX in 0 until outputWidth) {
                    var sum = biasValue

                    if (depthwise) {
                        val inBase = outChannel * inputHeight * inputWidth
                        val weightBase = outChannel * KERNEL * KERNEL
                        for (kernelY in 0 until KERNEL) {
                            val sourceY = outY * STRIDE - PADDING + kernelY
                            if (sourceY < 0 || sourceY >= inputHeight) continue
                            for (kernelX in 0 until KERNEL) {
                                val sourceX = outX * STRIDE - PADDING + kernelX
                                if (sourceX < 0 || sourceX >= inputWidth) continue
                                sum += input[inBase + sourceY * inputWidth + sourceX] *
                                    weight[weightBase + kernelY * KERNEL + kernelX]
                            }
                        }
                    } else {
                        for (inChannel in 0 until inputChannels) {
                            val inBase = inChannel * inputHeight * inputWidth
                            val weightBase = (outChannel * inputChannels + inChannel) * KERNEL * KERNEL
                            for (kernelY in 0 until KERNEL) {
                                val sourceY = outY * STRIDE - PADDING + kernelY
                                if (sourceY < 0 || sourceY >= inputHeight) continue
                                for (kernelX in 0 until KERNEL) {
                                    val sourceX = outX * STRIDE - PADDING + kernelX
                                    if (sourceX < 0 || sourceX >= inputWidth) continue
                                    sum += input[inBase + sourceY * inputWidth + sourceX] *
                                        weight[weightBase + kernelY * KERNEL + kernelX]
                                }
                            }
                        }
                    }

                    output[outBase + outY * outputWidth + outX] = if (sum > 0f) sum else 0f
                }
            }
        }

        return Buffer(output, outputHeight, outputWidth)
    }

    private fun softmax(logits: FloatArray): Float {
        var maximum = logits[0]
        for (index in 1 until logits.size) maximum = maxOf(maximum, logits[index])
        var sum = 0.0
        for (value in logits) sum += kotlin.math.exp((value - maximum).toDouble())
        return (kotlin.math.exp((logits[1] - maximum).toDouble()) / sum).toFloat()
    }

    private fun parse(bytes: ByteArray): List<Tensor> {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(MAGIC.size)
        buffer.get(magic)
        require(magic.contentEquals(MAGIC)) {
            "not a wake-word model: expected ${MAGIC.decodeToString()}, got ${magic.decodeToString()}"
        }

        val count = buffer.int
        require(count in 1..64) { "implausible tensor count $count" }

        return List(count) {
            val length = buffer.int
            require(length in 1..1_000_000) { "implausible tensor length $length" }
            val values = FloatArray(length)
            buffer.asFloatBuffer().get(values)
            buffer.position(buffer.position() + length * Float.SIZE_BYTES)
            Tensor(values)
        }
    }

    private class Block(
        val depthWeight: FloatArray,
        val depthBias: FloatArray,
        val pointWeight: FloatArray,
        val pointBias: FloatArray,
    )

    companion object {
        private const val TAG = "Lacia.Wake"

        const val CHANNELS = 32
        const val BLOCK_COUNT = 3
        private const val KERNEL = 3
        private const val STRIDE = 2
        private const val PADDING = 1

        private val MAGIC = "LACIAW01".toByteArray(Charsets.US_ASCII)

        const val DEFAULT_ASSET = "model-wake/lacia-wake.bin"

        fun fromAssets(context: Context, assetPath: String = DEFAULT_ASSET): WakeModel {
            val bytes = context.applicationContext.assets.open(assetPath).use { it.readBytes() }
            Log.i(TAG, "wake model ready (${bytes.size / 1024} KB)")
            return WakeModel(bytes)
        }
    }
}
