package dev.lacia.app.settings

import android.content.Context

/**
 * Language-model settings as entered on the device.
 *
 * Values live in the app's private preferences, so changing the provider, address, model or key
 * takes effect on the next turn with no rebuild and no key compiled into the package.
 *
 * `local.properties` still supplies the *defaults*, which keeps a checkout runnable without
 * touching the UI. Anything saved here wins over those defaults.
 *
 * Storage note: preferences are private to the app (mode private), which on a non-rooted device
 * means other apps cannot read them. They are not encrypted at rest, so a rooted device or an
 * unlocked-and-debugged one exposes the key. That is the usual trade for a development build;
 * production would use the Keystore.
 */
class LlmSettingsStore(context: Context) {

    private val preferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(): LlmSettings = LlmSettings(
        providerId = preferences.getString(KEY_PROVIDER, null) ?: DEFAULT_PROVIDER,
        baseUrl = preferences.getString(KEY_BASE_URL, null) ?: DEFAULT_BASE_URL,
        model = preferences.getString(KEY_MODEL, null) ?: DEFAULT_MODEL,
        apiKey = preferences.getString(KEY_API_KEY, null) ?: DEFAULT_API_KEY,
    )

    fun save(settings: LlmSettings) {
        preferences.edit()
            .putString(KEY_PROVIDER, settings.providerId)
            .putString(KEY_BASE_URL, settings.baseUrl)
            .putString(KEY_MODEL, settings.model)
            .putString(KEY_API_KEY, settings.apiKey)
            .apply()
    }

    /** Forgets the saved values and falls back to the build-time defaults. */
    fun clear() {
        preferences.edit().clear().apply()
    }

    companion object {
        private const val FILE = "lacia.llm"

        private const val KEY_PROVIDER = "provider"
        private const val KEY_BASE_URL = "baseUrl"
        private const val KEY_MODEL = "model"
        private const val KEY_API_KEY = "apiKey"

        // Filled in by the build from local.properties; empty when not set there.
        private val DEFAULT_PROVIDER = dev.lacia.app.BuildConfig.LLM_PROVIDER
        private val DEFAULT_BASE_URL = dev.lacia.app.BuildConfig.LLM_BASE_URL
        private val DEFAULT_MODEL = dev.lacia.app.BuildConfig.LLM_MODEL
        private val DEFAULT_API_KEY = dev.lacia.app.BuildConfig.LLM_API_KEY
    }
}

data class LlmSettings(
    val providerId: String,
    val baseUrl: String,
    val model: String,
    val apiKey: String,
) {
    /** What the settings screen shows as the address when the field is left empty. */
    fun effectiveBaseUrl(preset: String): String = baseUrl.ifBlank { preset }
}
