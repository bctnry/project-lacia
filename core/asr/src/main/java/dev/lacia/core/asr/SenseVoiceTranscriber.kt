package dev.lacia.core.asr

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * On-device recognition with SenseVoice, one model for Mandarin, English, Cantonese, Japanese
 * and Korean.
 *
 * Why this replaced the streaming bilingual Zipformer:
 *
 * - **It sees the whole utterance.** A streaming model decodes in fixed chunks and can only emit
 *   text for audio it has already consumed, so short commands lost their last words ("hi how are
 *   you" became "HI HOW"). An offline model gets the complete buffer, so nothing is left waiting
 *   for a chunk boundary.
 * - **It is markedly better at Mandarin**, which is what most of this app's use looks like.
 * - **Language detection is per utterance** (`language = "auto"`), so a sentence that switches
 *   between Chinese and English is handled by one model without a routing decision.
 *
 * The trade is latency: it runs after the user stops talking, on the whole utterance, rather than
 * producing partial text while they speak. On a phone this is a few hundred milliseconds for a
 * command, which is a good trade for not losing words. It also costs 240 MB against the previous
 * 200 MB.
 *
 * The model is a single `.onnx` file plus a token table; see models/README.md.
 */
class SenseVoiceTranscriber(
    context: Context,
    private val modelAssetDir: String = DEFAULT_ASSET_DIR,
) : Transcriber {

    private val appContext = context.applicationContext

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    private val recognizerMutex = Mutex()

    override fun transcribe(pcm: Flow<ShortArray>): Flow<AsrEvent> = flow {
        val engine = try {
            ensureRecognizer()
        } catch (throwable: Throwable) {
            emit(AsrEvent.Error(throwable.message ?: "the speech model could not be loaded", throwable))
            return@flow
        }

        // The whole utterance goes in at once. At 16 kHz this is 32 KB per second of audio, so a
        // 20 s ceiling from the segmenter is 640 KB of shorts.
        val samples = ArrayList<Short>(32_000)
        pcm.collect { block -> block.forEach { samples.add(it) } }

        if (samples.isEmpty()) {
            emit(AsrEvent.Error("no audio reached the transcriber"))
            return@flow
        }

        val audio = FloatArray(samples.size) { index -> samples[index] / 32768.0f }
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(audio, SAMPLE_RATE)
            engine.decode(stream)
            val text = engine.getResult(stream).text.trim()
            Log.d(TAG, "decoded ${samples.size} samples: '$text'")
            if (text.isEmpty()) {
                emit(AsrEvent.Error("nothing was recognised in that audio"))
            } else {
                emit(AsrEvent.Final(text))
            }
        } finally {
            stream.release()
        }
    }.flowOn(Dispatchers.Default)

    override suspend fun warmUp() {
        // 240 MB of weights, read and initialised by native code. Callers include the main thread
        // at app start, where the previous version froze the screen for four seconds and skipped
        // two hundred frames; the load belongs on a worker whatever the caller does.
        withContext(Dispatchers.Default) {
            runCatching { ensureRecognizer() }
                .onFailure { Log.w(TAG, "speech model failed to load during warm-up", it) }
        }
    }

    private suspend fun ensureRecognizer(): OfflineRecognizer {
        recognizer?.let { return it }

        return recognizerMutex.withLock {
            recognizer?.let { return it }

            if (appContext.assets.list(modelAssetDir).orEmpty().isEmpty()) {
                error(
                    "No speech model at assets/$modelAssetDir. " +
                        "Run ./scripts/fetch-sensevoice-model.sh and rebuild.",
                )
            }

            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = "$modelAssetDir/$MODEL",
                        // "auto" detects the language per utterance, which is what makes a
                        // mixed Chinese/English sentence work without a routing decision.
                        language = "auto",
                        useInverseTextNormalization = true,
                    ),
                    tokens = "$modelAssetDir/$TOKENS",
                    numThreads = 2,
                    modelType = "sense_voice",
                ),
            )

            Log.i(TAG, "loading SenseVoice model from assets/$modelAssetDir")
            val created = OfflineRecognizer(appContext.assets, config).also { recognizer = it }
            Log.i(TAG, "SenseVoice recognizer ready")
            created
        }
    }

    companion object {
        private const val TAG = "Lacia.Asr"
        const val SAMPLE_RATE = 16_000
        const val DEFAULT_ASSET_DIR = "model-sensevoice"

        private const val MODEL = "model.int8.onnx"
        private const val TOKENS = "tokens.txt"
    }
}
