package dev.lacia.app.peripheral

import java.io.DataInputStream
import java.io.File
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Decides whether a finished session is worth keeping, or is one of the two
 * things the device's energy gate cannot tell apart from speech: a single
 * knock (the gate opens on a 60 ms transient, then records 3.5 s of silence
 * behind it) and a room that simply is not quiet.
 *
 * Measured on the actual hardware, at the firmware's current input gain
 * (`MIC_PGA_DB` in `recorder.c`), the files split cleanly:
 *
 * | what                | sustained (p95 of 20 ms frames) |
 * |---------------------|---------------------------------|
 * | silence / a click   | -54 … -72 dBFS                  |
 * | speech at wrist     | -27 … -40 dBFS                  |
 *
 * Those numbers were measured on a unit running at unity gain (its PGA write
 * was being reset by the speaker codec before the firmware learned to apply it
 * last). The firmware now defaults to [REFERENCE_GAIN_DB] dB, which lifts every
 * one of them by the same amount, so the table is shifted rather than re-guessed:
 * `assess(file, gainDb)` moves the sustained floor by how far the calibrated
 * gain sits from [REFERENCE_GAIN_DB]. `MAX_BURST_DB` is a ratio and survives
 * any gain.
 *
 * Sessions are 20 s … 20 min of PCM16 mono, so the analysis streams the file
 * instead of loading it: 38 MB at the cap, with only the per-frame levels kept.
 */
object RecordingQuality {

    enum class Verdict {
        KEEP,

        /** Under [MIN_DURATION_MS]: nothing a person said. */
        TOO_SHORT,

        /** The sustained level never clears the noise floor: an empty room. */
        TOO_QUIET,

        /** One loud frame over silence: a knock, a case bump, the codec popping. */
        CLICK_ONLY,
    }

    data class Assessment(
        val durationMs: Long,
        /** 95th percentile of the 20 ms frame levels, dBFS. */
        val sustainedDb: Double,
        /** Loudest frame minus the sustained level, dB. */
        val burstDb: Double,
        val verdict: Verdict,
    ) {
        val keep: Boolean get() = verdict == Verdict.KEEP
    }

    /** 1.5 s: the firmware already drops sub-800 ms sessions; this is the phone's own floor. */
    const val MIN_DURATION_MS = 1500L

    /**
     * The firmware's default total input gain (`DEFAULT_GAIN_DB` in recorder.c),
     * which is 30 dB above the unity-gain chain the populations were measured on.
     */
    const val REFERENCE_GAIN_DB = 30

    /**
     * At [REFERENCE_GAIN_DB], anything below this is the microphone's own noise:
     * a quiet room reads about -43 dBFS there, quiet speech sits 20 dB higher.
     */
    const val MIN_SUSTAINED_DBFS = -40.0

    /** A 25 dB spike over the rest of the file is an impact, not a voice. */
    const val MAX_BURST_DB = 25.0

    private const val FRAME_MILLIS = 20

    /**
     * @param gainDb the device's total input gain, as reported on the wire
     *   (contract v3). A device calibrated louder shifts the floor up with it.
     */
    fun assess(file: File, gainDb: Int = REFERENCE_GAIN_DB): Assessment =
        runCatching { analyse(file, gainDb) }
            .getOrElse { Assessment(0, -120.0, 0.0, Verdict.TOO_SHORT) }

    private fun analyse(file: File, gainDb: Int): Assessment {
        val audio = readWav(file) ?: return Assessment(0, -120.0, 0.0, Verdict.TOO_SHORT)
        if (audio.samples < audio.sampleRate / 2) {
            // Less than half a second of audio, whatever the header claims.
            return Assessment(audio.durationMs, -120.0, 0.0, Verdict.TOO_SHORT)
        }
        val frames = audio.frameLevelsDb()
        if (frames.isEmpty()) return Assessment(audio.durationMs, -120.0, 0.0, Verdict.TOO_SHORT)

        val sorted = frames.sorted()
        val sustained = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.size - 1)]
        val burst = max(0.0, frames.max() - sustained)

        val floor = MIN_SUSTAINED_DBFS + (gainDb - REFERENCE_GAIN_DB)
        val verdict = when {
            audio.durationMs < MIN_DURATION_MS -> Verdict.TOO_SHORT
            sustained < floor -> Verdict.TOO_QUIET
            burst > MAX_BURST_DB -> Verdict.CLICK_ONLY
            else -> Verdict.KEEP
        }
        return Assessment(audio.durationMs, sustained, burst, verdict)
    }

    // ---- WAV reading ----

    private class Audio(
        val sampleRate: Int,
        val samples: Long,
        /** Frame levels, computed on the way in so the samples are never all held. */
        val levels: List<Double>,
    ) {
        val durationMs: Long get() = samples * 1000L / sampleRate

        fun frameLevelsDb(): List<Double> = levels
    }

    /**
     * Reads the RIFF header the firmware writes (PCM16 mono 16 kHz) and streams
     * the data chunk. Returns null when there is no usable audio at all.
     */
    private fun readWav(file: File): Audio? {
        if (file.length() < 44) return null
        DataInputStream(file.inputStream().buffered(1 shl 16)).use { input ->
            // Little-endian helpers instead of java.lang.Short.reverseBytes, which
            // is not on every API level this app ships to.
            fun readInt(): Int =
                input.readUnsignedByte() or
                    (input.readUnsignedByte() shl 8) or
                    (input.readUnsignedByte() shl 16) or
                    (input.readUnsignedByte() shl 24)

            fun readShort(): Int =
                input.readUnsignedByte() or (input.readUnsignedByte() shl 8)

            fun skip(count: Long) {
                var left = count
                while (left > 0) {
                    val skipped = input.skip(left)
                    if (skipped <= 0) {
                        if (input.read() < 0) return
                        left--
                    } else {
                        left -= skipped
                    }
                }
            }

            if (readInt() != fourcc("RIFF")) return null
            readInt() // file size, not trusted
            if (readInt() != fourcc("WAVE")) return null

            var sampleRate = 16000
            var channels = 1
            var bits = 16
            var dataBytes = 0L
            while (true) {
                val id = runCatching { readInt() }.getOrNull() ?: break
                val size = runCatching { readInt() }.getOrNull() ?: break
                if (size < 0) break
                when (id) {
                    fourcc("fmt ") -> { // "fmt "
                        readShort() // audio format
                        channels = readShort().coerceAtLeast(1)
                        sampleRate = readInt().let { if (it in 8000..96000) it else 16000 }
                        skip(6) // byte rate + block align
                        bits = readShort()
                        skip((size - 16).toLong().coerceAtLeast(0))
                    }
                    fourcc("data") -> {
                        dataBytes = size.toLong()
                        break
                    }
                    else -> skip(size.toLong())
                }
            }
            if (dataBytes <= 0 || bits != 16) return null

            val frameSamples = sampleRate * FRAME_MILLIS / 1000
            val bytesPerSample = 2 * channels
            val levels = ArrayList<Double>(1024)
            val buffer = ByteArray(frameSamples * bytesPerSample)
            var total = 0L
            var carry = 0

            while (true) {
                val want = buffer.size - carry
                val read = input.read(buffer, carry, want)
                if (read <= 0) break
                val filled = carry + read
                var offset = 0
                while (filled - offset >= buffer.size) {
                    levels.add(levelOf(buffer, offset, frameSamples, channels))
                    total += frameSamples
                    offset += buffer.size
                }
                carry = filled - offset
                if (carry > 0) System.arraycopy(buffer, offset, buffer, 0, carry)
            }
            // A trailing partial frame shorter than 20 ms only matters when the
            // whole file is shorter than one — the caller's duration check
            // already covers that case.
            return Audio(sampleRate, total, levels)
        }
    }

    private fun levelOf(buffer: ByteArray, offset: Int, frames: Int, channels: Int): Double {
        var sum = 0.0
        for (index in 0 until frames) {
            val base = offset + index * 2 * channels
            val sample = ((buffer[base + 1].toInt() shl 8) or (buffer[base].toInt() and 0xff)).toShort()
            val value = sample / 32768.0
            sum += value * value
        }
        val rms = sqrt(sum / frames)
        return 20.0 * log10(rms + 1e-9)
    }

    /**
     * A four-character chunk id as the little-endian int [readInt] produces it:
     * the file's first byte is the low byte of the value.
     */
    private fun fourcc(id: String): Int =
        (id[0].code) or (id[1].code shl 8) or (id[2].code shl 16) or (id[3].code shl 24)
}
