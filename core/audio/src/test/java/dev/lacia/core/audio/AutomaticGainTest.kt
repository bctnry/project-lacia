package dev.lacia.core.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin
import kotlin.math.sqrt

class AutomaticGainTest {

    private fun feed(amplitude: Double, blocks: Int, gain: AutomaticGain): List<ShortArray> =
        (0 until blocks).map { block ->
            val start = block * 320
            val samples = ShortArray(320) { index ->
                (amplitude * sin(2.0 * Math.PI * 220.0 * (start + index) / 16_000.0) * 32768)
                    .toInt().toShort()
            }
            gain.apply(samples)
        }

    private fun rms(blocks: List<ShortArray>): Double {
        var sum = 0.0
        var count = 0
        for (block in blocks) {
            for (sample in block) {
                sum += sample.toDouble() * sample
                count++
            }
        }
        return sqrt(sum / count) / 32768.0
    }

    @Test
    fun `quiet speech is lifted towards the target`() {
        val gain = AutomaticGain()
        val quiet = feed(amplitude = 900.0 / 32768.0, blocks = 20, gain = gain)

        assertTrue("gain should rise, was ${gain.currentGain}", gain.currentGain > 2.0)
        assertTrue("output should be louder", rms(quiet) > 0.01)
    }

    @Test
    fun `steady room noise is not amplified`() {
        val gain = AutomaticGain()
        feed(amplitude = 200.0 / 32768.0, blocks = 60, gain = gain)

        assertEquals("noise must stay at unity, was ${gain.currentGain}", 1.0, gain.currentGain, 0.05)
    }

    @Test
    fun `loud audio is left alone`() {
        val gain = AutomaticGain()
        feed(amplitude = 0.5, blocks = 20, gain = gain)

        assertEquals(1.0, gain.currentGain, 0.01)
    }

    @Test
    fun `silence does not pump the noise floor`() {
        val gain = AutomaticGain()
        val silence = (0 until 50).map { gain.apply(ShortArray(320)) }

        assertEquals(1.0, gain.currentGain, 0.001)
        assertEquals(0.0, rms(silence), 0.0)
    }

    @Test
    fun `a loud block brings the gain down quickly`() {
        val gain = AutomaticGain()
        feed(amplitude = 0.01, blocks = 30, gain = gain)
        val lifted = gain.currentGain
        feed(amplitude = 0.8, blocks = 3, gain = gain)

        assertTrue("gain should fall from $lifted, was ${gain.currentGain}", gain.currentGain < lifted)
    }
}
