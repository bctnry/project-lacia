package dev.lacia.app.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import dev.lacia.app.LaciaApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Speech recognition on behalf of other apps.
 *
 * This exists because the system requires it: a voice interaction service is rejected with
 * "No recognitionService specified" unless `interaction_service.xml` names one, and a rejected
 * service never appears in the "digital assistant app" picker. It is also genuinely used — when
 * another app asks the assistant to listen, the system binds this service.
 *
 * It reuses the same microphone path as a spoken turn: capture, endpoint, transcribe with the same
 * on-device model. The only difference is that the text is handed back to the caller instead of
 * being routed to a skill.
 */
class LaciaRecognitionService : RecognitionService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    @SuppressLint("MissingPermission") // checked below; RECORD_AUDIO is a manifest permission
    override fun onStartListening(recognizerIntent: Intent, listener: Callback) {
        job?.cancel()

        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted) {
            Log.w(TAG, "RECORD_AUDIO not granted; refusing to listen")
            listener.error(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            return
        }

        val application = applicationContext as? LaciaApplication
        if (application == null) {
            listener.error(SpeechRecognizer.ERROR_CLIENT)
            return
        }

        job = scope.launch {
            listener.beginningOfSpeech()
            val text = runCatching { application.engine.transcribeMicrophone() }
                .onFailure { Log.w(TAG, "recognition failed", it) }
                .getOrNull()
            listener.endOfSpeech()

            if (text.isNullOrBlank()) {
                listener.error(SpeechRecognizer.ERROR_NO_MATCH)
            } else {
                listener.results(
                    Bundle().apply {
                        putStringArrayList(
                            SpeechRecognizer.RESULTS_RECOGNITION,
                            arrayListOf(text),
                        )
                        putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, floatArrayOf(1.0f))
                    },
                )
            }
        }
    }

    override fun onStopListening(listener: Callback) {
        job?.cancel()
        job = null
    }

    override fun onCancel(listener: Callback) {
        job?.cancel()
        job = null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "Lacia.Recognition"
    }
}
