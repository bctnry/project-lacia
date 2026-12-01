package dev.lacia.core.voice

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Turns a recording into a voice vector.
 *
 * The model is CAM++ trained on English VoxCeleb (3D-Speaker), 30 MB, run through the sherpa-onnx
 * library the recogniser already ships. Nothing about it is specific to a phrase: it answers "who
 * does this sound like", which is the question the wake word cannot answer.
 */
class SherpaSpeakerEmbedder(
    context: Context,
    private val assetDir: String = DEFAULT_ASSET_DIR,
) : AutoCloseable {

    private val appContext = context.applicationContext
    private var extractor: SpeakerEmbeddingExtractor? = null
    private val mutex = Mutex()

    /** Unit-length embedding, or null when the model is missing or the audio is unusable. */
    suspend fun embedding(pcm: ShortArray): FloatArray? {
        if (pcm.size < MIN_SAMPLES) {
            Log.w(TAG, "recording too short for a voice vector: ${pcm.size} samples")
            return null
        }

        val model = try {
            ensureExtractor()
        } catch (throwable: Throwable) {
            Log.e(TAG, "speaker model unavailable", throwable)
            return null
        }

        return withContext(Dispatchers.Default) {
            val started = System.currentTimeMillis()
            runCatching {
                val stream = model.createStream()
                try {
                    val samples = FloatArray(pcm.size) { pcm[it] / 32768.0f }
                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    SpeakerMath.unit(model.compute(stream))
                } finally {
                    stream.release()
                }
            }.onFailure {
                Log.e(TAG, "could not compute an embedding", it)
            }.getOrNull().also {
                Log.d(TAG, "embedding of ${pcm.size / SAMPLE_RATE}.${pcm.size % SAMPLE_RATE / 100}s " +
                    "in ${System.currentTimeMillis() - started} ms")
            }
        }
    }

    private suspend fun ensureExtractor(): SpeakerEmbeddingExtractor {
        extractor?.let { return it }

        return mutex.withLock {
            extractor?.let { return it }

            if (appContext.assets.list(assetDir).orEmpty().isEmpty()) {
                error("No speaker model at assets/$assetDir. Run ./scripts/fetch-speaker-model.sh and rebuild.")
            }

            Log.i(TAG, "loading the speaker model from assets/$assetDir")
            val created = SpeakerEmbeddingExtractor(
                assetManager = appContext.assets,
                config = SpeakerEmbeddingExtractorConfig(
                    model = "$assetDir/$MODEL",
                    numThreads = 2,
                ),
            )
            extractor = created
            Log.i(TAG, "speaker model ready, ${created.dim()} dimensions")
            created
        }
    }

    override fun close() {
        extractor?.release()
        extractor = null
    }

    companion object {
        private const val TAG = "Lacia.Voice"
        private const val SAMPLE_RATE = 16_000
        private const val MODEL = "campplus.onnx"
        const val DEFAULT_ASSET_DIR = "model-speaker"

        /** 250 ms — below this an embedding is noise. */
        private const val MIN_SAMPLES = 4_000
    }
}
