package dev.lacia.core.audio

import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.sqrt

/**
 * Runs the segmenter over a real bilingual recording and reports what it captured.
 *
 * This exists because "it cut my sentence short" is impossible to debug from logcat alone: the
 * question is how much of the waveform the voice activity detector decided to keep. Feeding a
 * known recording through the same code path that runs on the device answers that without a
 * microphone.
 *
 * The file is 10 s of Mandarin and English speech with natural pauses, so a segmenter that stops
 * at the first 600 ms pause is doing what it was told. The numbers printed here are what matters.
 */
class VadSegmenterTest {

    private val blockMs = 20L
    private val blockFrames = 320

    @Test
    fun `report what each detector captures`() = runBlocking {
        val blocks = readBlocks("sample-zh-en.wav")
        val totalMs = blocks.size * blockMs

        println("=== level profile (100 ms windows) ===")
        blocks.chunked(5).forEachIndexed { index, window ->
            val rms = window.flatMap { it.toList() }.let { samples ->
                sqrt(samples.sumOf { it.toDouble() * it } / samples.size)
            }
            val at = index * 100L
            val bar = "#".repeat((rms / 200).toInt().coerceAtMost(40))
            println("%5d ms  rms=%6.0f %s".format(at, rms, bar))
        }

        val full = VadSegmenter(AdaptiveVad()).collect(blocks.asFlow(), blockMs)
        println("adaptive, full volume  -> ${describe(full)}")

        // Where the fixed threshold actually breaks matters for explaining the failure, so measure
        // it instead of asserting it.
        for (scale in listOf(1.0, 0.5, 0.25, 0.15, 0.10)) {
            val scaled = blocks.map { block ->
                ShortArray(block.size) { (block[it] * scale).toInt().toShort() }
            }
            val fixed = VadSegmenter(EnergyVad(700.0)).collect(scaled.asFlow(), blockMs)
            val adaptive = VadSegmenter(AdaptiveVad()).collect(scaled.asFlow(), blockMs)
            println(
                "volume x%.2f  fixed700 -> %-46s adaptive -> %s"
                    .format(scale, describe(fixed), describe(adaptive)),
            )
        }
        println("total ${totalMs} ms")

        val quiet = blocks.map { block -> ShortArray(block.size) { (block[it] * 0.25).toInt().toShort() } }
        val adaptiveQuiet = VadSegmenter(AdaptiveVad()).collect(quiet.asFlow(), blockMs)

        assertNotNull("adaptive detector must capture quiet speech", adaptiveQuiet)
        assertTrue(
            "adaptive detector kept only ${adaptiveQuiet!!.pcm.size * blockMs} ms",
            adaptiveQuiet.pcm.size * blockMs >= 1_500,
        )
    }

    private fun describe(segment: VadSegmenter.Segment?): String =
        if (segment == null) {
            "no segment"
        } else {
            "speech ${segment.speechStartMs}..${segment.speechEndMs} ms, kept ${segment.pcm.size * blockMs} ms"
        }

    private fun readBlocks(resource: String): List<ShortArray> {
        val file = File(javaClass.classLoader!!.getResource(resource)!!.toURI())
        val bytes = file.readBytes()

        var offset = 12
        var dataStart = -1
        var dataSize = 0
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = (bytes[offset + 4].toInt() and 0xFF) or
                ((bytes[offset + 5].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 6].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 7].toInt() and 0xFF) shl 24)
            if (id == "data") {
                dataStart = offset + 8
                dataSize = size
                break
            }
            offset += 8 + size + (size % 2)
        }
        require(dataStart >= 0) { "no data chunk" }

        val end = minOf(dataStart + dataSize, bytes.size)
        val samples = ShortArray((end - dataStart) / 2) { index ->
            val low = bytes[dataStart + index * 2].toInt() and 0xFF
            val high = bytes[dataStart + index * 2 + 1].toInt()
            ((high shl 8) or low).toShort()
        }
        return samples.toList().chunked(blockFrames).map { it.toShortArray() }
    }
}
