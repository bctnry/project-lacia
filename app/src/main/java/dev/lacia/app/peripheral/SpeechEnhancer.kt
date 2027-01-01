package dev.lacia.app.peripheral

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserDpdfNetModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.WaveReader
import java.io.File

/**
 * Voice-specialised noise suppression on the phone, using the speech-enhancement
 * models the sherpa-onnx build already carries (contract-independent: this is a
 * post-processing step over the device's WAV, not part of the peripheral wire).
 *
 * The device records PCM16 16 kHz mono, which is exactly what both models take,
 * so nothing is resampled on the way in. GTCRN is 523 KB and the default;
 * DPDFNet is ~8.4 MB and suppresses more, at more CPU.
 *
 * Nothing here is realtime: recordings are enhanced once, on publish.
 */
class SpeechEnhancer(context: Context) {

    enum class Model(val wire: String, val assetDir: String, val asset: String) {
        GTCRN("gtcrn", "model-gtcrn", "gtcrn_simple.onnx"),
        DPDFNET("dpdfnet", "model-dpdfnet", "dpdfnet_baseline.onnx");

        companion object {
            fun of(wire: String?): Model = entries.firstOrNull { it.wire == wire } ?: GTCRN
        }
    }

    private val assets = context.applicationContext.assets
    private var denoiser: OfflineSpeechDenoiser? = null
    private var loaded: Model? = null

    /**
     * A file larger than this is left alone. The offline API holds the whole
     * clip twice as Float32 (in and out), so a 20-minute session would need
     * ~150 MB; the cap keeps that off phones that would not survive it. The
     * firmware's session cap is 20 minutes, so this is a real case, not a
     * theoretical one.
     */
    private val sizeCapBytes = 5 * 60 * 32_000L

    /** The model is fetched by scripts/fetch-enhancement-models.sh, not committed. */
    fun isAvailable(model: Model): Boolean =
        runCatching { assets.list(model.assetDir).orEmpty().isNotEmpty() }.getOrDefault(false)

    /**
     * Reads [source] (PCM16 WAV), suppresses noise and writes [target]. Returns
     * false for every failure — missing model, unsupported input, native error —
     * so callers can fall back to the raw file instead of losing the recording.
     */
    @Synchronized
    fun enhance(source: File, target: File, model: Model): Boolean {
        if (!isAvailable(model)) return false
        if (source.length() > sizeCapBytes) {
            Log.i(TAG, "skipping enhancement: ${source.length()} bytes is past the cap")
            return false
        }
        return runCatching {
            val engine = ensure(model)
            val wave = WaveReader.readWave(source.absolutePath)
            if (wave.samples.isEmpty()) {
                Log.w(TAG, "no samples in ${source.name}")
                return false
            }
            val denoised = engine.run(wave.samples, wave.sampleRate)
            target.parentFile?.mkdirs()
            val saved = denoised.save(target.absolutePath)
            if (!saved) Log.w(TAG, "could not write ${target.name}")
            saved
        }.onFailure { Log.e(TAG, "enhancement failed for ${source.name}", it) }
            .getOrDefault(false)
    }

    /** Drops the loaded model; the next enhance() pays the load again. */
    @Synchronized
    fun release() {
        denoiser?.release()
        denoiser = null
        loaded = null
    }

    private fun ensure(model: Model): OfflineSpeechDenoiser {
        denoiser?.let { if (loaded == model) return it }
        release()
        val config = OfflineSpeechDenoiserConfig(
            model = OfflineSpeechDenoiserModelConfig(
                gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(
                    model = if (model == Model.GTCRN) "${model.assetDir}/${model.asset}" else "",
                ),
                dpdfnet = OfflineSpeechDenoiserDpdfNetModelConfig(
                    model = if (model == Model.DPDFNET) "${model.assetDir}/${model.asset}" else "",
                    // The limit is how much the model may attenuate a bin, in dB.
                    // At 0 the STFT shapes disagree and upstream reports it cannot
                    // apply any limit at all, which in practice zeroed the output;
                    // 12 dB is the documented "strong but not destructive" setting.
                    attenuationLimitDb = if (model == Model.DPDFNET) 12.0f else 0.0f,
                ),
                numThreads = 1,
            ),
        )
        Log.i(TAG, "loading speech enhancer ${model.wire}")
        return OfflineSpeechDenoiser(assets, config).also {
            denoiser = it
            loaded = model
        }
    }

    private companion object {
        const val TAG = "Lacia.Enhance"
    }
}
