package dev.lacia.core.wake

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The phone and the training pipeline must agree on every number before the network's opinion
 * means anything. `hey16.raw` is a real 1.3 s recording of the phrase at 16 kHz; the two `.bin`
 * files are what `training/wake-word/features.py` produced from it. A mismatch here shows up on the
 * device as a model that scores silence and speech the same way, which is hard to diagnose from
 * logcat alone.
 */
class LogMelTest {

    @Test
    fun `log mel matches the training pipeline`() {
        val pcm = readPcm("hey16.raw")
        val expected = readFloats("hey16-mel.bin")
        val actual = LogMel().compute(pcm)

        assertEquals("frame count", expected.size, actual.size)
        for (index in expected.indices) {
            assertEquals("value $index", expected[index], actual[index], 2e-2f)
        }
    }

    @Test
    fun `normalised window matches the training pipeline`() {
        val pcm = readPcm("hey16.raw")
        val expected = readFloats("hey16-window.bin")
        val logMel = LogMel()
        val actual = logMel.window(logMel.compute(pcm), startFrame = 0)

        assertEquals("window size", expected.size, actual.size)
        for (index in expected.indices) {
            assertEquals("value $index", expected[index], actual[index], 2e-2f)
        }
    }

    private fun readPcm(name: String): ShortArray {
        val bytes = resource(name)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val samples = ShortArray(bytes.size / 2) { buffer.short }
        return samples
    }

    private fun readFloats(name: String): FloatArray {
        val bytes = resource(name)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(bytes.size / 4) { buffer.float }
    }

    private fun resource(name: String): ByteArray {
        val stream = checkNotNull(javaClass.getResourceAsStream("/$name")) { "missing $name" }
        return DataInputStream(stream).use { it.readBytes() }
    }
}
