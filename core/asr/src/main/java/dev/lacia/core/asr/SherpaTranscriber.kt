package dev.lacia.core.asr

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * On-device speech recognition with sherpa-onnx, using a streaming Zipformer transducer.
 *
 * Bilingual on purpose: the zh-en model transcribes Mandarin and English from one set of
 * weights, including sentences that mix the two, which is what actual phone usage looks like.
 * Vosk cannot do this — it ships one model per language, so bilingual means two engines and a
 * decision about which result to trust.
 *
 * The native library comes from `com.bihe0832.android:lib-sherpa-onnx`, a third-party
 * repackaging on Maven Central. It carries the real `com.k2fsa.sherpa.onnx` API classes and
 * `libsherpa-onnx-jni.so` for four ABIs. The official distribution is a GitHub tarball, which is
 * not resolvable by Gradle. Verify the bundled version before depending on a newly added config
 * field; see models/README.md.
 *
 * Endpointing stays with [dev.lacia.core.audio.VadSegmenter]. `enableEndpoint = false` here on
 * purpose, so there is exactly one owner of "the user stopped talking".
 *
 * Partials are not emitted: the pipeline hands over a complete utterance rather than a live
 * stream, so a partial would be a lie. Wiring a shared audio channel is the M1.5 upgrade.
 */
class SherpaTranscriber(
    context: Context,
    private val modelAssetDir: String = DEFAULT_ASSET_DIR,
) : Transcriber {

    private val appContext = context.applicationContext

    @Volatile
    private var recognizer: OnlineRecognizer? = null

    private val recognizerMutex = Mutex()

    override fun transcribe(pcm: Flow<ShortArray>): Flow<AsrEvent> = flow {
        val engine = try {
            ensureRecognizer()
        } catch (throwable: Throwable) {
            emit(AsrEvent.Error(throwable.message ?: "the speech model could not be loaded", throwable))
            return@flow
        }

        val stream = engine.createStream()
        try {
            var blocks = 0
            var samples = 0L
            pcm.collect { block ->
                stream.acceptWaveform(block.toFloatSamples(), SAMPLE_RATE)
                blocks++
                samples += block.size
                while (engine.isReady(stream)) {
                    engine.decode(stream)
                }
            }
            Log.d(TAG, "fed $blocks blocks ($samples samples)")

            // Streaming encoders emit nothing until they have a full chunk plus lookahead, which
            // is more than a short command provides. "hi how are you" is about 1.2 s of audio and
            // produced an empty result without this tail; a second of silence gives the decoder
            // frames to flush.
            stream.acceptWaveform(FloatArray(SILENCE_TAIL_SAMPLES), SAMPLE_RATE)

            // No inputFinished() here. Sherpa's own examples feed, decode while isReady, then
            // read the result; calling inputFinished() on this build kills the process.
            while (engine.isReady(stream)) {
                engine.decode(stream)
            }

            val text = engine.getResult(stream).text.trim()
            Log.d(TAG, "decoded: '$text'")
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
        runCatching { ensureRecognizer() }
            .onFailure { Log.w(TAG, "speech model failed to load during warm-up", it) }
    }

    private suspend fun ensureRecognizer(): OnlineRecognizer {        recognizer?.let { return it }

        return recognizerMutex.withLock {
            recognizer?.let { return it }

            if (appContext.assets.list(modelAssetDir).orEmpty().isEmpty()) {
                error(
                    "No speech model at assets/$modelAssetDir. " +
                        "Run ./scripts/fetch-sherpa-model.sh and rebuild.",
                )
            }

            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "$modelAssetDir/$ENCODER",
                        decoder = "$modelAssetDir/$DECODER",
                        joiner = "$modelAssetDir/$JOINER",
                    ),
                    tokens = "$modelAssetDir/$TOKENS",
                    numThreads = 2,
                    modelType = "zipformer",
                ),
                // The VAD owns endpointing. Two endpointers is one too many.
                enableEndpoint = false,
                decodingMethod = "greedy_search",
            )

            Log.i(TAG, "loading sherpa-onnx model from assets/$modelAssetDir")
            val created = OnlineRecognizer(appContext.assets, config).also { recognizer = it }
            Log.i(TAG, "sherpa-onnx recognizer ready")
            created
        }
    }

    /** sherpa takes float samples in [-1, 1]; our pipeline carries 16-bit PCM. */
    private fun ShortArray.toFloatSamples(): FloatArray =
        FloatArray(size) { index -> this[index] / 32768.0f }

    companion object {
        private const val TAG = "Lacia.Asr"
        const val SAMPLE_RATE = 16_000
        const val DEFAULT_ASSET_DIR = "model-zh-en"

        // Stable names, so scripts/fetch-sherpa-model.sh can rename upstream files.
        //
        // The decoder is deliberately the fp32 file: sherpa's own examples pair an int8
        // encoder and joiner with the fp32 decoder, and the size difference is 0.8 MB against
        // the 182 MB encoder, so there is nothing to gain from quantising it.
        private const val ENCODER = "encoder.int8.onnx"
        private const val DECODER = "decoder.onnx"
        private const val JOINER = "joiner.int8.onnx"
        private const val TOKENS = "tokens.txt"

        /** One second of silence at 16 kHz, fed at the end so short commands decode. */
        private const val SILENCE_TAIL_SAMPLES = 16_000
    }
}
