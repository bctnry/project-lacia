package dev.lacia.core.asr

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException

/**
 * On-device speech recognition with Vosk.
 *
 * Chosen over sherpa-onnx for one practical reason: sherpa publishes binaries only as GitHub
 * release archives, and Vosk publishes an AAR to Maven Central, so this builds without vendoring
 * a 45 MB tarball into the repo. Vosk's model is Apache-2.0 and runs offline.
 *
 * It fits the existing [Transcriber] contract exactly, which is the point of that contract:
 * `acceptWaveForm` takes the same `ShortArray` of 16 kHz PCM that the VAD already produced, so
 * there is still one microphone tap in the app.
 *
 * Trade-offs accepted for now, all measurable later:
 * - The small English model is ~40 MB and noticeably less accurate than a large Zipformer or
 *   Whisper. Fine for commands, marginal for free-form dictation.
 * - The model is copied out of assets into app storage on first run, so it occupies roughly
 *   twice its size on disk.
 * - A `Recognizer` is created per turn. Cheap (model load is the expensive part, and that is
 *   cached), but it means no cross-turn state.
 */
class VoskTranscriber(
    context: Context,
    private val modelAssetDir: String = DEFAULT_ASSET_DIR,
) : Transcriber {

    private val appContext = context.applicationContext

    @Volatile
    private var model: Model? = null

    private val modelMutex = Mutex()

    override fun transcribe(pcm: Flow<ShortArray>): Flow<AsrEvent> = flow {
        val loaded = try {
            ensureModel()
        } catch (throwable: Throwable) {
            emit(AsrEvent.Error(throwable.message ?: "the speech model could not be loaded", throwable))
            return@flow
        }

        val recognizer = try {
            Recognizer(loaded, SAMPLE_RATE.toFloat())
        } catch (throwable: Throwable) {
            emit(AsrEvent.Error("Vosk could not open a recognizer", throwable))
            return@flow
        }

        try {
            pcm.collect { block ->
                if (recognizer.acceptWaveForm(block, block.size)) {
                    val finalText = field(recognizer.result, "text")
                    if (finalText.isNotBlank()) emit(AsrEvent.Final(finalText))
                } else {
                    val partial = field(recognizer.partialResult, "partial")
                    if (partial.isNotBlank()) emit(AsrEvent.Partial(partial))
                }
            }

            val text = field(recognizer.finalResult, "text")
            if (text.isNotBlank()) {
                emit(AsrEvent.Final(text))
            } else {
                emit(AsrEvent.Error("nothing was recognised in that audio"))
            }
        } finally {
            recognizer.close()
        }
    }.flowOn(Dispatchers.Default)

    override suspend fun warmUp() {
        runCatching { ensureModel() }
            .onFailure { Log.w(TAG, "Vosk model failed to load during warm-up", it) }
    }

    private suspend fun ensureModel(): Model {
        model?.let { return it }

        return modelMutex.withLock {
            model?.let { return it }

            val directory = withContext(Dispatchers.IO) { prepareModelDirectory() }
            val loaded = withContext(Dispatchers.IO) { Model(directory.absolutePath) }
            model = loaded
            Log.i(TAG, "Vosk model loaded from ${directory.absolutePath}")
            loaded
        }
    }

    /**
     * Vosk needs a real directory, not an asset stream, so the model is unpacked once into app
     * storage. [MODEL_VERSION] in the marker file is what makes an asset bump re-extract.
     */
    private fun prepareModelDirectory(): File {
        val target = File(appContext.filesDir, modelAssetDir)
        val marker = File(target, READY_MARKER)
        if (marker.isFile && marker.readText() == MODEL_VERSION) return target

        val children = appContext.assets.list(modelAssetDir).orEmpty()
        if (children.isEmpty()) {
            throw IOException(
                "No speech model at assets/$modelAssetDir. " +
                    "Run ./scripts/fetch-vosk-model.sh and rebuild, or keep MockTranscriber in " +
                    "LaciaApplication while you work on something else.",
            )
        }

        Log.i(TAG, "unpacking speech model from assets/$modelAssetDir (first run only)")
        if (target.exists()) target.deleteRecursively()
        copyAssetTree(modelAssetDir, target)
        marker.writeText(MODEL_VERSION)
        return target
    }

    private fun copyAssetTree(assetPath: String, target: File) {
        val children = appContext.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            appContext.assets.open(assetPath).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            return
        }
        target.mkdirs()
        for (child in children) {
            copyAssetTree("$assetPath/$child", File(target, child))
        }
    }

    private fun field(json: String, name: String): String =
        runCatching { JSONObject(json).optString(name) }.getOrDefault("")

    private companion object {
        const val TAG = "Lacia.Asr"
        const val SAMPLE_RATE = 16_000
        const val DEFAULT_ASSET_DIR = "model-en"
        const val READY_MARKER = ".unpacked"

        /** Bump when the asset model changes, so installed copies are re-extracted. */
        const val MODEL_VERSION = "vosk-model-small-en-us-0.15"
    }
}
