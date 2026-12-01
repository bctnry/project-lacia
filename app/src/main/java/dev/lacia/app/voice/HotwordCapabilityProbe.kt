package dev.lacia.app.voice

import android.content.Context
import android.util.Log

/**
 * Reports what this device actually lets a third-party assistant do.
 *
 * ## The finding that matters
 *
 * `AlwaysOnHotwordDetector` and `HotwordDetectionService` are **not in the public SDK**.
 * Verified against `android-35`:
 *
 *     unzip -l $ANDROID_HOME/platforms/android-35/android.jar | grep service/voice
 *
 * lists `VoiceInteractionService`, `VoiceInteractionSession`, `VoiceInteractionSessionService`
 * and their nested types. Nothing else. There is no public API to enrol a keyphrase, and none to
 * receive screen-off hotword audio.
 *
 * Consequence, stated plainly: a third-party app cannot use the system hotword path. Always-on
 * wake word means a foreground service with `foregroundServiceType="microphone"`, your own model,
 * and a notification the user can see. That is the whole supported surface. The privileged path
 * (preinstalled app, or OEM partnership) is a different product.
 *
 * This is why the scaffold does not pretend to enrol anything.
 *
 * What the probe still tells you, at runtime, per device:
 *
 * - whether we hold the assistant role or are the active voice interaction service (both are
 *   public, both affect what the system routes to us);
 * - whether the hidden hotword classes happen to be loadable on this build. They are on some
 *   OEM ROMs and blocked by hidden-API enforcement on others. Either answer is worth having
 *   before you decide whether a device-specific hack is even on the table.
 */
class HotwordCapabilityProbe(private val context: Context) {

    fun run() {
        Log.i(TAG, "assistant role held     : ${AssistSetup.holdsAssistantRole(context)}")
        Log.i(TAG, "assistant service active: ${AssistSetup.isActiveService(context)}")
        reportHiddenApiReachability()
        Log.i(
            TAG,
            "supported path for always-on wake word: foreground service " +
                "(foregroundServiceType=microphone) + an in-process model. " +
                "The system hotword APIs are not public.",
        )
    }

    private fun reportHiddenApiReachability() {
        for (className in HIDDEN_CLASSES) {
            val loaded = runCatching { Class.forName(className, false, context.classLoader) }
            if (loaded.isSuccess) {
                Log.w(
                    TAG,
                    "$className is loadable on this build. It is not public API: it can change " +
                        "or be blocked at any release, so treat any dependency on it as " +
                        "device-specific and temporary.",
                )
            } else {
                val reason = loaded.exceptionOrNull()?.javaClass?.simpleName ?: "unknown"
                Log.i(TAG, "$className not reachable ($reason). Normal case; keep using the FGS path.")
            }
        }
    }

    private companion object {
        const val TAG = "Lacia.Hotword"

        val HIDDEN_CLASSES = listOf(
            "android.service.voice.AlwaysOnHotwordDetector",
            "android.service.voice.HotwordDetectionService",
        )
    }
}
