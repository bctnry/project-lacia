package dev.lacia.core.router

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Intent classification over hashed character n-grams, in plain Kotlin.
 *
 * The grammar can only answer sentences someone wrote a template for. This is the layer that
 * covers the rest of the ways people ask: hash every 2-4 character n-gram of the sentence into a
 * bucket, sum the matching rows of a learned first layer, one ReLU, one linear layer, softmax.
 * About 150 lookups per sentence and roughly a megabyte of weights, so the cost is microseconds —
 * far below the speech recogniser it runs after.
 *
 * Character n-grams are why this works in both languages with one model: Chinese and English are
 * both just sequences of characters to it, and it needs no tokenizer, no vocabulary and no second
 * inference runtime in the APK.
 *
 * The output is a guess, not a command. The router uses it to choose a skill, keeps the grammar
 * ahead of it for exact matches, and falls back to the language model when the confidence is low
 * or the winning label needs arguments the classifier cannot supply.
 */
class IntentClassifier(bytes: ByteArray) {

    data class Guess(val label: String, val confidence: Float)

    private val buckets: Int
    private val hidden: Int
    private val labels: List<String>
    private val weightScale: Float
    private val firstLayer: ByteArray
    private val firstBias: FloatArray
    private val secondLayer: FloatArray
    private val secondBias: FloatArray

    init {
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(MAGIC.size).also { buffer.get(it) }
        require(magic.contentEquals(MAGIC)) {
            "not an intent model: expected ${MAGIC.decodeToString()}"
        }

        buckets = buffer.int
        hidden = buffer.int
        val classes = buffer.int
        require(buckets in 1..(1 shl 20)) { "implausible bucket count $buckets" }
        require(hidden in 1..1024) { "implausible hidden width $hidden" }
        require(classes in 1..64) { "implausible class count $classes" }

        weightScale = buffer.float
        firstLayer = ByteArray(buckets * hidden).also { buffer.get(it) }

        firstBias = FloatArray(hidden) { buffer.float }
        secondLayer = FloatArray(hidden * classes) { buffer.float }
        secondBias = FloatArray(classes) { buffer.float }

        labels = List(classes) {
            val length = buffer.int
            val label = ByteArray(length).also { buffer.get(it) }
            label.decodeToString()
        }
    }

    /** The winning intent and its probability. */
    fun classify(text: String): Guess {
        val probabilities = scores(text)
        var best = 0
        for (index in probabilities.indices) {
            if (probabilities[index] > probabilities[best]) best = index
        }
        return Guess(labels[best], probabilities[best])
    }

    /** Softmax over the four intents, in the order the model was trained with. */
    fun scores(text: String): FloatArray {
        val counts = HashMap<Int, Float>(256)
        val crc = CRC32()
        val padded = "<${normalise(text)}>"

        for (size in 2..4) {
            for (start in 0..padded.length - size) {
                crc.reset()
                crc.update(padded.substring(start, start + size).toByteArray(Charsets.UTF_8))
                val bucket = (crc.value % buckets).toInt()
                counts[bucket] = (counts[bucket] ?: 0f) + 1f
            }
        }

        var squared = 0f
        for (value in counts.values) squared += value * value
        val norm = if (squared > 0f) sqrt(squared) else 1f

        val activation = firstBias.copyOf()
        for ((bucket, count) in counts) {
            val weight = count / norm
            val base = bucket * hidden
            for (unit in 0 until hidden) {
                activation[unit] += weight * (firstLayer[base + unit].toInt() * weightScale)
            }
        }
        for (unit in activation.indices) {
            if (activation[unit] < 0f) activation[unit] = 0f
        }

        val logits = secondBias.copyOf()
        for (unit in 0 until hidden) {
            val value = activation[unit]
            if (value == 0f) continue
            val base = unit * labels.size
            for (label in labels.indices) {
                logits[label] += value * secondLayer[base + label]
            }
        }

        var maximum = logits[0]
        for (value in logits) maximum = maxOf(maximum, value)
        var total = 0.0
        for (value in logits) total += exp((value - maximum).toDouble())
        return FloatArray(logits.size) { exp((logits[it] - maximum).toDouble()).toFloat() / total.toFloat() }
    }

    private fun normalise(text: String): String = buildString {
        var gap = false
        for (character in text.lowercase()) {
            if (character.isLetterOrDigit() || character == '_') {
                if (gap && isNotEmpty()) append(' ')
                append(character)
                gap = false
            } else {
                gap = true
            }
        }
    }

    companion object {
        private val MAGIC = "LACIAR01".toByteArray(Charsets.US_ASCII)
    }
}
