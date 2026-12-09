package dev.lacia.app.peripheral

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

/**
 * The phone-side quality gate. Two directions matter and both are tested here:
 * the things the device's energy gate lets through by mistake (a knock, an empty
 * room) must be dropped, and real audio must survive untouched — including a
 * file the firmware itself produced, so a header or layout change on the device
 * shows up as a failing test instead of silently deleting recordings.
 */
class RecordingQualityTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun steadyToneIsKept() {
        val file = writeWav(seconds = 4.0, amplitude = 0.20) // about -14 dBFS
        val assessment = RecordingQuality.assess(file)
        assertEquals(RecordingQuality.Verdict.KEEP, assessment.verdict)
        assertTrue(assessment.sustainedDb > -25.0)
    }

    @Test
    fun emptyRoomIsDropped() {
        val file = writeWav(seconds = 5.0, amplitude = 0.0)
        val assessment = RecordingQuality.assess(file)
        assertFalse(assessment.keep)
        assertEquals(RecordingQuality.Verdict.TOO_QUIET, assessment.verdict)
    }

    @Test
    fun oneKnockOverSilenceIsDropped() {
        // What the wrist gate actually produces on a case bump: 60 ms of
        // energy, then the 3.5 s hangover of silence.
        val file = writeWav(seconds = 5.0, amplitude = 0.0) { index ->
            val knockEnd = 16_000 * 60 / 1000
            if (index < knockEnd) {
                (0.5 * 32767.0 * sin(2.0 * PI * 900.0 * index / 16_000.0)).toInt().toShort()
            } else {
                0
            }
        }
        val assessment = RecordingQuality.assess(file)
        assertFalse(assessment.keep)
    }

    @Test
    fun halfSecondSessionIsDropped() {
        val file = writeWav(seconds = 0.6, amplitude = 0.30)
        val assessment = RecordingQuality.assess(file)
        assertFalse(assessment.keep)
        assertEquals(RecordingQuality.Verdict.TOO_SHORT, assessment.verdict)
    }

    @Test
    fun speechLikeBurstsAreKept() {
        // Alternating loud and quiet stretches, the shape a voice leaves behind.
        val file = writeWav(seconds = 4.0, amplitude = 0.0) { index ->
            val inWord = (index / 3_200) % 2 == 0
            if (inWord) {
                (0.10 * 32767.0 * sin(2.0 * PI * 220.0 * index / 16_000.0)).toInt().toShort()
            } else {
                (0.002 * 32767.0 * sin(2.0 * PI * 90.0 * index / 16_000.0)).toInt().toShort()
            }
        }
        val assessment = RecordingQuality.assess(file)
        assertEquals(RecordingQuality.Verdict.KEEP, assessment.verdict)
    }

    @Test
    fun realFirmwareRecordingPasses() {
        // Pulled from the board: the 440 Hz double tone from the self-test, the
        // exact PCM16/16 kHz/44-byte-header layout the recorder writes.
        val source = javaClass.getResourceAsStream("/peripheral/device-tone.wav")
            ?: error("fixture missing")
        val file = folder.newFile("device-tone.wav")
        source.use { input -> file.outputStream().use { input.copyTo(it) } }

        val assessment = RecordingQuality.assess(file)
        assertEquals(
            "a device recording must survive the filter untouched " +
                "(sustained ${assessment.sustainedDb} dBFS, burst ${assessment.burstDb} dB)",
            RecordingQuality.Verdict.KEEP,
            assessment.verdict,
        )
        assertTrue(assessment.durationMs in 8_000..9_000)
    }

    @Test
    fun theFloorFollowsTheCalibratedGain() {
        // The same performance, recorded by a device calibrated 12 dB quieter:
        // it lands 12 dB lower and must not be mistaken for an empty room.
        val file = writeWav(seconds = 4.0, amplitude = 0.006) // about -44 dBFS
        assertEquals(
            RecordingQuality.Verdict.KEEP,
            RecordingQuality.assess(file, gainDb = 18).verdict,
        )
        assertEquals(
            RecordingQuality.Verdict.TOO_QUIET,
            RecordingQuality.assess(file, gainDb = 30).verdict,
        )
    }

    @Test
    fun garbageDoesNotCrash() {
        val file = folder.newFile("garbage.wav")
        file.writeBytes(ByteArray(100) { 0x7f })
        assertFalse(RecordingQuality.assess(file).keep)
    }

    /**
     * Minimal RIFF/WAVE writer: PCM16 mono 16 kHz with the same 44-byte header
     * the firmware produces, so the analyser is exercised through the real path.
     */
    private fun writeWav(
        seconds: Double,
        amplitude: Double,
        sample: ((Int) -> Short)? = null,
    ): File {
        val rate = 16_000
        val count = (rate * seconds).toInt()
        val data = ByteArray(count * 2)
        for (index in 0 until count) {
            val value = sample?.invoke(index)
                ?: (amplitude * 32767.0 * sin(2.0 * PI * 440.0 * index / rate)).toInt().toShort()
            data[index * 2] = (value.toInt() and 0xff).toByte()
            data[index * 2 + 1] = ((value.toInt() shr 8) and 0xff).toByte()
        }
        val header = java.io.ByteArrayOutputStream()
        fun int(value: Int) {
            header.write(value and 0xff)
            header.write((value shr 8) and 0xff)
            header.write((value shr 16) and 0xff)
            header.write((value shr 24) and 0xff)
        }
        fun short(value: Int) {
            header.write(value and 0xff)
            header.write((value shr 8) and 0xff)
        }
        header.write("RIFF".toByteArray())
        int(36 + data.size)
        header.write("WAVE".toByteArray())
        header.write("fmt ".toByteArray())
        int(16)
        short(1) // PCM
        short(1) // mono
        int(rate)
        int(rate * 2)
        short(2)
        short(16)
        header.write("data".toByteArray())
        int(data.size)

        val file = folder.newFile("test-${System.nanoTime()}.wav")
        file.outputStream().use { out ->
            out.write(header.toByteArray())
            out.write(data)
        }
        return file
    }
}
