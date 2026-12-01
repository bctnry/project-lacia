package dev.lacia.core.wake

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The Kotlin forward pass must produce the same probability as PyTorch on the same window, or the
 * threshold picked during training means nothing on the phone.
 *
 * `hey16-window.bin` is the normalised feature window for `hey16.raw`; `hey16-score.txt` is what
 * the trained model answered. Both are written by `training/wake-word/train.py`.
 */
class WakeModelTest {

    @Test
    fun `forward pass matches training`() {
        val weights = resource("lacia-wake.bin")
        val window = floats("hey16-window.bin")
        val expected = resource("hey16-score.txt").toString(Charsets.US_ASCII).trim().toFloat()

        val actual = WakeModel(weights).score(window)

        assertEquals(expected.toDouble(), actual.toDouble(), 2e-3)
    }

    private fun floats(name: String): FloatArray {
        val bytes = resource(name)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buffer.float }
    }

    private fun resource(name: String): ByteArray {
        val stream = checkNotNull(javaClass.getResourceAsStream("/$name")) { "missing $name" }
        return stream.use { it.readBytes() }
    }
}
