package dev.lacia.app.settings

import android.content.Context

/**
 * The user's taste for how the agent narrates long tasks, kept apart from the wake and model
 * stores because it is neither — it is how chatty the phone agent is *while it works*.
 *
 * The key maps to a [dev.lacia.core.router.phone.SpeechCadence] preset; resolved per episode,
 * so changing it applies from the next task without touching anything that is running.
 */
class AssistantSettings(context: Context) {

    private val preferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var cadenceKey: String
        get() = preferences.getString(KEY_CADENCE, null) ?: dev.lacia.core.router.phone.SpeechCadence.KEY_STANDARD
        set(value) = preferences.edit().putString(KEY_CADENCE, value).apply()

    private companion object {
        const val FILE = "lacia.assistant"
        const val KEY_CADENCE = "speech-cadence"
    }
}
