package dev.lacia.app.voice

import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.util.Log

/**
 * The component the system binds when this app holds the assistant role.
 *
 * Almost nothing happens here in M0. The interesting work is:
 *
 * - The system telling us we are live ([onReady]), which is when it is safe to probe for
 *   hotword support.
 * - Screen-off hotword, which needs a `HotwordDetectionService` (see the note in
 *   AndroidManifest.xml). That class is intentionally left out of the scaffold.
 *
 * Keep this class free of pipeline logic. It is a lifecycle shell; the session and the engine
 * do the actual work.
 */
class LaciaVoiceInteractionService : VoiceInteractionService() {

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate")
    }

    override fun onReady() {
        super.onReady()
        Log.i(TAG, "onReady")
        HotwordCapabilityProbe(this).run()
    }

    override fun onShutdown() {
        Log.i(TAG, "onShutdown")
        super.onShutdown()
    }

    /**
     * Not called by the framework as an assist entry point — kept so the M0 spike has an obvious
     * place to inspect the bundle the system actually hands a request. Delete once real assist
     * handling lands.
     */
    private fun logAssistArgs(args: Bundle?) {
        Log.i(TAG, "assist args keys = ${args?.keySet()?.joinToString()}")
    }

    private companion object {
        const val TAG = "Lacia.VoiceService"
    }
}
