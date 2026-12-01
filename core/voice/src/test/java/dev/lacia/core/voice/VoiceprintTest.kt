package dev.lacia.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate's arithmetic, pinned down without a model: a similar voice passes, a different one does
 * not, and the threshold never leaves the range where the owner can still get in.
 */
class VoiceprintTest {

    @Test
    fun `cosine of a vector with itself is one`() {
        val vector = floatArrayOf(1f, 2f, 3f, 4f)
        assertEquals(1f, SpeakerMath.cosine(vector, vector), 1e-5f)
    }

    @Test
    fun `cosine is unaffected by loudness`() {
        val quiet = floatArrayOf(0.1f, 0.2f, 0.3f)
        val loud = floatArrayOf(10f, 20f, 30f)
        assertEquals(1f, SpeakerMath.cosine(quiet, loud), 1e-5f)
    }

    @Test
    fun `a similar voice passes and a different one does not`() {
        val mine = floatArrayOf(1f, 1f, 0f, 0f)
        val similar = floatArrayOf(1f, 0.9f, 0.1f, 0f)
        val different = floatArrayOf(0f, 0f, 1f, 1f)

        val profile = Voiceprint(
            centroid = SpeakerMath.unit(mine),
            threshold = 0.5f,
            enrollmentCount = 3,
        )

        assertTrue(profile.matches(similar))
        assertFalse(profile.matches(different))
    }

    @Test
    fun `a voiceprint needs three recordings`() {
        val one = listOf(floatArrayOf(1f, 0f, 0f))
        assertNull(VoiceprintBuilder.build(one))
    }

    @Test
    fun `the threshold sits below the user's own worst recording`() {
        // Four similar-but-not-identical recordings of the same voice.
        val embeddings = listOf(
            floatArrayOf(1f, 0.10f, 0.05f),
            floatArrayOf(1f, 0.12f, 0.02f),
            floatArrayOf(1f, 0.08f, 0.07f),
        )
        val profile = VoiceprintBuilder.build(embeddings)
        assertNotNull(profile)
        requireNotNull(profile)

        assertTrue(profile.threshold <= 0.60f)
        for (embedding in embeddings) {
            assertTrue(
                "an enrollment recording must pass its own gate",
                profile.score(embedding) >= profile.threshold,
            )
        }
    }

    @Test
    fun `the threshold is never low enough to admit everything`() {
        // Three recordings that agree only loosely: the floor has to hold.
        val embeddings = listOf(
            floatArrayOf(1f, 0f, 0f, 0f),
            floatArrayOf(1f, 1f, 0f, 0f),
            floatArrayOf(1f, 0f, 1f, 0f),
        )
        val profile = VoiceprintBuilder.build(embeddings)!!
        assertTrue(profile.threshold >= 0.40f)
    }

    @Test
    fun `agreement reports how alike the recordings are`() {
        val consistent = listOf(
            floatArrayOf(1f, 0.1f, 0.1f),
            floatArrayOf(1f, 0.1f, 0.1f),
            floatArrayOf(1f, 0.1f, 0.1f),
        )
        assertTrue(VoiceprintBuilder.agreement(consistent) > 0.99f)

        val inconsistent = listOf(
            floatArrayOf(1f, 0f, 0f),
            floatArrayOf(0f, 1f, 0f),
            floatArrayOf(0f, 0f, 1f),
        )
        // Three mutually unrelated recordings meet only at their average: 1/sqrt(3).
        assertTrue(VoiceprintBuilder.agreement(inconsistent) < 0.60f)
    }
}
