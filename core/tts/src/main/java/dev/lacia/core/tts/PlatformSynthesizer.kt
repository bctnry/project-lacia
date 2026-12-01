package dev.lacia.core.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import dev.lacia.core.common.Phrases
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Wraps the platform TTS engine.
 *
 * Good enough for v1 and zero dependencies, but be aware of what it costs you:
 *
 * - It is a system service, so latency after `speak()` varies by device and engine. Expect
 *   100-300 ms to first audio, occasionally worse on OEM engines.
 * - Voices differ per device, so your assistant has a different personality on every phone.
 * - It cannot stream: the whole string is synthesised before any of it plays.
 *
 * Piper (ONNX, on-device, streaming, fixed voice) is the intended replacement when consistency
 * matters. Keep this class behind [Synthesizer] so that swap is a one-line change.
 *
 * Concurrency: one instance is shared by every entry point (debug screen, session), so engine
 * creation is guarded by a mutex and always happens on the main thread.
 */
class PlatformSynthesizer(context: Context) : Synthesizer {

    private val appContext = context.applicationContext

    @Volatile
    private var engine: TextToSpeech? = null

    @Volatile
    private var currentLanguage: java.util.Locale? = null

    private val initMutex = Mutex()

    private suspend fun ensureEngine(): TextToSpeech? {
        engine?.let { return it }

        return initMutex.withLock {
            // Re-check inside the lock: another caller may have finished while we waited.
            engine?.let { return it }

            val result = CompletableDeferred<Boolean>()

            // The TextToSpeech constructor needs a Looper, so pin creation to the main thread
            // rather than trusting whoever called speak().
            val created = withContext(Dispatchers.Main) {
                TextToSpeech(appContext) { status ->
                    result.complete(status == TextToSpeech.SUCCESS)
                }
            }
            engine = created

            if (!result.await()) {
                Log.w(TAG, "TTS engine failed to initialise; is a speech engine installed?")
                engine = null
                return null
            }

            Log.i(TAG, "speech engine ${created.defaultEngine} ready")
            Log.i(TAG, "languages: ${created.availableLanguages.map { it.toLanguageTag() }}")
            created.voices?.forEach { Log.i(TAG, "voice: ${it.locale.toLanguageTag()} ${it.name}") }

            val languageResult = created.setLanguage(Locale.getDefault())
            if (languageResult == TextToSpeech.LANG_MISSING_DATA ||
                languageResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                Log.w(TAG, "no voice data for ${Locale.getDefault()}; falling back to en-US")
                created.setLanguage(Locale.US)
            }

            created
        }
    }

    override suspend fun warmUp() {
        ensureEngine()
    }

    override suspend fun speak(text: String) {
        val tts = ensureEngine() ?: return
        applyLanguage(tts, text)
        val utteranceId = "lacia-${System.nanoTime()}"

        suspendCancellableCoroutine<Unit> { continuation ->
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit

                override fun onDone(id: String?) {
                    if (id == utteranceId && continuation.isActive) continuation.resume(Unit)
                }

                // Abstract in the platform class and deprecated: the two-argument overload below
                // is the one actually called on modern Android. Kept because the class will not
                // compile without it.
                @Deprecated("Deprecated in Java; see onError(String, Int).")
                override fun onError(id: String?) {
                    if (id == utteranceId && continuation.isActive) continuation.resume(Unit)
                }

                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId && continuation.isActive) {
                        Log.w(TAG, "utterance $id failed with code $errorCode")
                        continuation.resume(Unit)
                    }
                }
            })

            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)

            continuation.invokeOnCancellation { tts.stop() }
        }
    }

    /**
     * Picks a voice from the text, not from the device locale.
     *
     * A Mandarin reply read by an English voice is unintelligible, and the user's phone language
     * says nothing about which language they just spoke. `setLanguage` per switch is not free,
     * so it is only called when the language actually changes.
     */
    private fun applyLanguage(tts: TextToSpeech, text: String) {
        // The device locale is the wrong default here. On a phone set to Chinese, an English reply
        // was handed to a Chinese voice and read with Chinese phonetics — the "bad TTS" that
        // started this. The text decides the language; the locale only breaks the tie when the
        // platform has no voice for that language.
        val preferred = if (Phrases.containsCjk(text)) {
            listOf(java.util.Locale.SIMPLIFIED_CHINESE, java.util.Locale.TRADITIONAL_CHINESE)
        } else {
            listOf(java.util.Locale.US, java.util.Locale.UK, java.util.Locale.ENGLISH)
        }

        if (preferred.firstOrNull() == currentLanguage) return
        if (currentLanguage != null && preferred.contains(currentLanguage)) return

        for (locale in preferred + java.util.Locale.getDefault()) {
            val result = tts.setLanguage(locale)
            if (result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED) {
                currentLanguage = locale
                Log.i(TAG, "speaking with ${locale.toLanguageTag()}: ${text.take(48)}")
                return
            }
        }

        Log.w(TAG, "no installed voice for $preferred; the reply will be mispronounced")
        currentLanguage = null
    }

    override fun stop() {
        engine?.stop()
    }

    override fun release() {
        engine?.stop()
        engine?.shutdown()
        engine = null
    }

    companion object {
        private const val TAG = "Lacia.Tts"
    }
}
