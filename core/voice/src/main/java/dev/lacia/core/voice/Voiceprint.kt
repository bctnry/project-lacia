package dev.lacia.core.voice

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A voiceprint: one 512-number vector that stands for "how this speaker sounds", plus the distance
 * at which a different voice is assumed to be speaking.
 *
 * The vector is the average of the enrollment recordings' embeddings, each normalised first so
 * that a loud recording cannot outvote a quiet one. The threshold is derived from the enrollment
 * itself: the closest of the user's own recordings to their own average sets the distance, and a
 * margin is subtracted, so the gate adapts to how consistent this person is on this phone.
 */
class Voiceprint(
    val centroid: FloatArray,
    val threshold: Float,
    val enrollmentCount: Int,
) {

    /** Cosine similarity in [-1, 1]. 1 is the enrollment average itself. */
    fun score(embedding: FloatArray): Float = SpeakerMath.cosine(centroid, embedding)

    fun matches(embedding: FloatArray): Boolean = score(embedding) >= threshold
}

/**
 * The arithmetic behind [Voiceprint], kept separate because it is the part that can be tested
 * without a model or a microphone.
 */
object SpeakerMath {

    /** Scales a vector to unit length; a zero vector is returned unchanged. */
    fun unit(vector: FloatArray): FloatArray {
        var sum = 0.0
        for (value in vector) sum += value.toDouble() * value
        val length = sqrt(sum).toFloat()
        if (length == 0f) return vector
        return FloatArray(vector.size) { vector[it] / length }
    }

    /** Cosine similarity. Inputs are normalised here, so callers need not. */
    fun cosine(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "different embedding sizes: ${a.size} and ${b.size}" }
        val left = unit(a)
        val right = unit(b)
        var dot = 0.0
        for (index in left.indices) dot += left[index].toDouble() * right[index]
        return dot.toFloat().coerceIn(-1f, 1f)
    }

    /** Average of normalised embeddings, itself normalised. */
    fun centroid(embeddings: List<FloatArray>): FloatArray {
        require(embeddings.isNotEmpty()) { "no embeddings" }
        val size = embeddings.first().size
        val sum = DoubleArray(size)
        for (embedding in embeddings) {
            require(embedding.size == size) { "mixed embedding sizes" }
            val normalised = unit(embedding)
            for (index in 0 until size) sum[index] += normalised[index]
        }
        val averaged = FloatArray(size) { (sum[it] / embeddings.size).toFloat() }
        return unit(averaged)
    }

    /** True when two vectors are close enough to be the same voice at [threshold]. */
    fun above(a: FloatArray, b: FloatArray, threshold: Float): Boolean =
        cosine(a, b) >= threshold

    /** Absolute difference, used only for reporting how far apart two enrollment recordings are. */
    fun spread(scores: List<Float>): Float =
        if (scores.isEmpty()) 0f else (scores.max() - scores.min()).let { abs(it) }
}

/**
 * Turns enrollment recordings into a [Voiceprint].
 *
 * The threshold rule is deliberately conservative in one direction only: it is never allowed above
 * [MAX_THRESHOLD]. A speaker model on one-and-a-half seconds of speech cannot reliably separate
 * two people with similar voices — measured here at roughly fifteen per cent equal error — so a
 * gate that only admits an exact match would reject its owner in ordinary use, and one that admits
 * anything similar would not be a gate. The chosen operating point favours letting the owner in.
 */
object VoiceprintBuilder {

    /** Three recordings are the minimum for an average to mean anything. */
    const val MIN_SAMPLES = 3

    /** How far below the user's own worst self-match a different voice must be. */
    private const val MARGIN = 0.10f

    /** Below this the gate would admit almost anyone; it is a floor, not a recommendation. */
    private const val MIN_THRESHOLD = 0.40f

    /** Above this the owner is rejected whenever they have a cold or hold the phone differently. */
    private const val MAX_THRESHOLD = 0.60f

    fun build(embeddings: List<FloatArray>): Voiceprint? {
        if (embeddings.size < MIN_SAMPLES) return null
        val centroid = SpeakerMath.centroid(embeddings)
        val selfScores = embeddings.map { SpeakerMath.cosine(centroid, it) }
        val threshold = (selfScores.min() - MARGIN).coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)
        return Voiceprint(centroid = centroid, threshold = threshold, enrollmentCount = embeddings.size)
    }

    /**
     * How well the recordings agree with each other, in [0, 1].
     *
     * Below roughly 0.8 the recordings are probably not all the same voice, or one of them caught a
     * different distance from the microphone; the setup screen reports this rather than silently
     * saving a blurred voiceprint.
     */
    fun agreement(embeddings: List<FloatArray>): Float {
        if (embeddings.size < 2) return 1f
        val centroid = SpeakerMath.centroid(embeddings)
        return embeddings.minOf { SpeakerMath.cosine(centroid, it) }
    }
}
