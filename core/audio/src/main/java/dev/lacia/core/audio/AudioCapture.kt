package dev.lacia.core.audio

import android.Manifest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

/**
 * Single microphone source for the whole pipeline.
 *
 * Wake word, VAD and ASR all read the *same* PCM stream. That matters: two consumers opening
 * `AudioRecord` separately gives you two devices' worth of clock drift and makes barge-in
 * impossible to reason about.
 *
 * Emits fixed-size blocks of 16-bit mono PCM at 16 kHz (20 ms by default), which is the format
 * every ASR model worth using wants.
 */
class AudioCapture(
    private val sampleRate: Int = SAMPLE_RATE,
    private val blockFrames: Int = SAMPLE_RATE / 50,
    /**
     * Lifts quiet speech to a level the recogniser can work with. The recordings from this phone
     * arrive around −35 dBFS RMS, which loses consonants; the gain is applied to every consumer of
     * this stream, so the wake gate and the ASR see the same audio.
     */
    private val automaticGain: AutomaticGain? = AutomaticGain(),
) {

    val blockDurationMs: Long = blockFrames * 1000L / sampleRate

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun blocks(): Flow<ShortArray> = flow {
        val minBufferBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        check(minBufferBytes > 0) {
            "This device cannot record 16 kHz mono PCM16 (getMinBufferSize = $minBufferBytes)"
        }

        val record = AudioRecord(
            // VOICE_RECOGNITION gives us the platform's noise suppression and, on most
            // devices, hardware echo cancellation. MIC is the wrong source here: it is tuned
            // for loudness, not for speech intelligibility.
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBufferBytes, blockFrames * 2 * 4),
        )

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            error("AudioRecord failed to initialise (state=${record.state})")
        }

        // Needed before barge-in becomes possible: without AEC the mic hears the assistant's
        // own voice and treats it as the user interrupting.
        val echoCanceller = runCatching {
            AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
        }.onFailure { Log.w(TAG, "AEC unavailable; barge-in will be unreliable", it) }
            .getOrNull()

        try {
            record.startRecording()
            Log.i(TAG, "capture started: ${sampleRate}Hz, block=${blockFrames}f (${blockDurationMs}ms)")
            var blocks = 0L
            while (coroutineContext.isActive) {
                val block = ShortArray(blockFrames)
                val read = record.read(block, 0, blockFrames)
                if (read < 0) {
                    error("AudioRecord.read failed with code $read")
                }
                if (read == 0) continue
                val complete = if (read == blockFrames) block else block.copyOf(read)
                emit(automaticGain?.apply(complete) ?: complete)

                // Once every five seconds: enough to tell whether quiet speech is being lifted,
                // without filling logcat.
                if (++blocks % 250 == 0L && automaticGain != null) {
                    Log.d(TAG, "automatic gain ${"%.2f".format(automaticGain.currentGain)}x")
                }
            }
        } finally {
            runCatching { record.stop() }
            record.release()
            echoCanceller?.release()
            Log.i(TAG, "capture stopped")
        }
    }.flowOn(Dispatchers.IO)

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val TAG = "Lacia.AudioCapture"
    }
}
