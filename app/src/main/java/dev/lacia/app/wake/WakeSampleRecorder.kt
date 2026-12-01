package dev.lacia.app.wake

import android.content.Context
import dev.lacia.core.audio.AdaptiveVad
import dev.lacia.core.audio.AudioCapture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Records samples of the wake phrase for training.
 *
 * The wake-word model is trained on synthetic voices, which is enough to prove the pipeline and
 * not enough to be reliable for one particular person. A dozen recordings of the actual speaker is
 * the cheapest improvement available, and this is how they get made: the same voice-activity
 * segmentation the detector uses, ten utterances, one wav each.
 *
 * These files stay in the app's private storage. They are pulled off the phone by hand, added to
 * training, and never uploaded anywhere.
 */
class WakeSampleRecorder(private val context: Context) {

    suspend fun record(target: Int, onProgress: (Int, Long) -> Unit): List<File> =
        withContext(Dispatchers.Default) {
            val directory = File(context.filesDir, DIRECTORY).apply { mkdirs() }
            val written = ArrayList<File>()
            val vad = AdaptiveVad()
            vad.reset()

            val buffer = ArrayList<ShortArray>()
            // Keep the audio just before the gate opens, so training samples begin where the word
            // begins rather than at its loudest syllable.
            val preRoll = ArrayDeque<ShortArray>()
            var preRollMs = 0L
            var started = false
            var silenceMs = 0L
            var utteranceMs = 0L

            // `takeWhile` is what ends the recording. Returning from inside `collect` only ends the
            // current block's callback; the collection itself would go on forever and the caller
            // would never see its files.
            AudioCapture().blocks().takeWhile { written.size < target }.collect { block ->
                val blockMs = block.size * 1000L / SAMPLE_RATE

                if (!started) {
                    if (vad.isSpeech(block)) {
                        started = true
                        silenceMs = 0
                        utteranceMs = blockMs
                        buffer.clear()
                        buffer += preRoll
                        buffer += block
                        preRoll.clear()
                        preRollMs = 0
                    } else {
                        preRoll += block
                        preRollMs += blockMs
                        while (preRollMs > PRE_ROLL_MS) {
                            preRollMs -= preRoll.removeFirst().size * 1000L / SAMPLE_RATE
                        }
                    }
                    return@collect
                }

                buffer += block
                utteranceMs += blockMs
                if (vad.isSpeech(block)) silenceMs = 0 else silenceMs += blockMs

                if (silenceMs < ENDPOINT_SILENCE_MS && utteranceMs < MAX_UTTERANCE_MS) return@collect

                started = false
                silenceMs = 0
                val pcm = concatenate(buffer)
                buffer.clear()

                if (pcm.size * 1000L / SAMPLE_RATE >= MIN_UTTERANCE_MS) {
                    val file = File(directory, "rec-${written.size + 1}-${System.currentTimeMillis()}.wav")
                    writeWav(file, pcm)
                    written += file
                    onProgress(written.size, pcm.size * 1000L / SAMPLE_RATE)
                }

            }

            written
        }

    private fun concatenate(blocks: List<ShortArray>): ShortArray {
        val output = ShortArray(blocks.sumOf { it.size })
        var offset = 0
        for (block in blocks) {
            block.copyInto(output, offset)
            offset += block.size
        }
        return output
    }

    private fun writeWav(file: File, pcm: ShortArray) {
        val dataSize = pcm.size * 2
        FileOutputStream(file).use { output ->
            val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray())
            header.putInt(36 + dataSize)
            header.put("WAVE".toByteArray())
            header.put("fmt ".toByteArray())
            header.putInt(16)
            header.putShort(1)
            header.putShort(1)
            header.putInt(SAMPLE_RATE)
            header.putInt(SAMPLE_RATE * 2)
            header.putShort(2)
            header.putShort(16)
            header.put("data".toByteArray())
            header.putInt(dataSize)
            output.write(header.array())

            val samples = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
            for (sample in pcm) samples.putShort(sample)
            output.write(samples.array())
        }
    }

    companion object {
        const val DIRECTORY = "wake-samples"

        /**
         * Reads back a 16-bit mono wav written by [writeWav].
         *
         * The data chunk is located rather than assumed to start at byte 44, because a file that
         * came from anywhere else may carry extra chunks before it.
         */
        fun readPcm(file: File): ShortArray {
            val bytes = file.readBytes()
            require(bytes.size >= 12) { "not a wav file: ${file.name}" }

            var offset = 12
            while (offset + 8 <= bytes.size) {
                val id = String(bytes, offset, 4, Charsets.US_ASCII)
                val size = ByteBuffer.wrap(bytes, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (id == "data") {
                    val start = offset + 8
                    val available = minOf(size, bytes.size - start).coerceAtLeast(0)
                    val samples = ShortArray(available / 2)
                    ByteBuffer.wrap(bytes, start, available).order(ByteOrder.LITTLE_ENDIAN)
                        .asShortBuffer()
                        .get(samples)
                    return samples
                }
                offset += 8 + size + (size and 1)
            }
            error("no data chunk in ${file.name}")
        }

        const val SAMPLE_RATE = 16_000
        private const val HEADER_BYTES = 44
        private const val ENDPOINT_SILENCE_MS = 600L
        private const val MAX_UTTERANCE_MS = 4_000L
        private const val MIN_UTTERANCE_MS = 350L
        private const val PRE_ROLL_MS = 300L
    }
}
