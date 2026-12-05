package dev.lacia.app.onboarding

import android.content.Context
import java.util.Locale

import dev.lacia.app.R

/**
 * What the first-run flow stores about itself.
 *
 * Only clear decisions live here. The language is kept as a tag plus the display label the user
 * picked, because the prototype asks for a saved *preference* — including a script choice, e.g.
 * simplified versus traditional Chinese — that the recogniser output will follow later; nothing in
 * the pipeline reads it yet. `serverUrl` keeps the self-hosted address typed during setup.
 *
 * `providerMode` is the onboarding's provider decision ("setup 1"), now also editable in
 * settings, and it decides which provider actually serves the agent's abilities:
 *
 * - [MODE_OFFICIAL]: the official deployment (pairing stored in [dev.lacia.app.server.DeviceCredentials]).
 * - [MODE_SELF_HOSTED]: the user's own deployment, the same pairing with their address.
 * - [MODE_LLM_ONLY]: the on-device language model, configured in settings.
 * - [MODE_NO_LLM]: no language model at all.
 *
 * A null value means the decision was never recorded (a check-out nobody onboarded, or a device
 * paired before this existed). The effective mode then derives from the pairing state: paired
 * devices are hosted, everything else is the build's on-device default.
 *
 * `completed` is the "first time onboarding (no local data)" boundary of the prototype: while it
 * is false the flow should be reachable, once true it should stay out of the way.
 */
class OnboardingStore(context: Context) {

    private val appContext = context.applicationContext

    private val preferences =
        appContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var completed: Boolean
        get() = preferences.getBoolean(KEY_COMPLETED, false)
        set(value) = preferences.edit().putBoolean(KEY_COMPLETED, value).apply()

    /** IETF language tag as entered by the language screen, e.g. `en`, `zh-Hant`, `yue`. */
    var language: String?
        get() = preferences.getString(KEY_LANGUAGE, null)
        set(value) = preferences.edit().putString(KEY_LANGUAGE, value).apply()

    /** The label exactly as shown on the language list, kept so the choice is traceable in settings. */
    var languageLabel: String?
        get() = preferences.getString(KEY_LANGUAGE_LABEL, null)
        set(value) = preferences.edit().putString(KEY_LANGUAGE_LABEL, value).apply()

    var selfHostedUrl: String?
        get() = preferences.getString(KEY_SERVER_URL, null)
        set(value) = preferences.edit().putString(KEY_SERVER_URL, value).apply()

    /**
     * The language the ASSISTANT replies in, or null to follow the conversation: fixed phrases
     * then follow the utterance (the CJK heuristic) and the model is asked to mirror the user.
     * A locked tag pins both the fixed phrases (Phrases.forTag) and the model's reply language.
     * Deliberately separate from [language], which is the app's screen language.
     */
    var assistantLanguage: String?
        get() = preferences.getString(KEY_ASSISTANT_LANGUAGE, null)
        set(value) = preferences.edit().putString(KEY_ASSISTANT_LANGUAGE, value).apply()

    /** One of [MODE_OFFICIAL], [MODE_SELF_HOSTED], [MODE_LLM_ONLY], [MODE_NO_LLM], or null. */
    var providerMode: String?
        get() = preferences.getString(KEY_PROVIDER_MODE, null)
        set(value) = preferences.edit().putString(KEY_PROVIDER_MODE, value).apply()

    /**
     * The mode actually in force: the stored decision is authoritative, and a device with no
     * recorded decision keeps working the way it was before the modes existed — a paired device
     * is hosted, an unpaired one runs the on-device model the build defaults to.
     */
    fun effectiveMode(): String {
        providerMode?.let { return it }
        val credentials = dev.lacia.app.server.DeviceCredentials(appContext)
        if (!credentials.isPaired) return MODE_LLM_ONLY
        val official = credentials.serverUrl == dev.lacia.app.server.DeviceCredentials.OFFICIAL_URL
        return if (official) MODE_OFFICIAL else MODE_SELF_HOSTED
    }

    companion object {
        private const val FILE = "lacia.onboarding"
        private const val KEY_COMPLETED = "completed"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_LANGUAGE_LABEL = "language-label"
        private const val KEY_SERVER_URL = "server-url"
        private const val KEY_PROVIDER_MODE = "provider-mode"
        private const val KEY_ASSISTANT_LANGUAGE = "assistant-language"

        const val MODE_OFFICIAL = "official"
        const val MODE_SELF_HOSTED = "self-hosted"
        const val MODE_LLM_ONLY = "llm-only"
        const val MODE_NO_LLM = "no-llm"
    }
}

/** One entry of the language list: the display label, the tag kept in storage, and search aliases. */
data class OnboardingLanguage(
    val tag: String,
    val label: String,
    val aliases: List<String>,
) {
    /** The prototype requires "yue", "cantonese" and 粤语 to find the same row. */
    fun matches(query: String): Boolean {
        val needle = query.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return true
        val haystack = buildList {
            add(label)
            add(tag)
            addAll(aliases)
        }.joinToString(" ").lowercase(Locale.ROOT)
        return needle.split(' ').all { part -> haystack.contains(part) }
    }

    companion object {
        /** The six entries of the prototype's list, in its order. */
        val ALL = listOf(
            OnboardingLanguage("en", "English", listOf("english", "en")),
            OnboardingLanguage("ja", "日本語 (Japanese)", listOf("japanese", "ja", "日本语", "日本")),
            OnboardingLanguage("ko", "한국어 (Korean)", listOf("korean", "ko", "韩语", "韩文", "朝鲜语")),
            OnboardingLanguage(
                "zh-Hans",
                "简体中文 (Chinese Simp.)",
                listOf("chinese", "simplified", "zh-hans", "中文", "简体中文", "简中"),
            ),
            OnboardingLanguage(
                "zh-Hant",
                "繁体中文 (Chinese Trad.)",
                listOf("traditional", "zh-hant", "繁体中文", "繁中", "正体中文"),
            ),
            OnboardingLanguage(
                "yue",
                "粤语 (Cantonese)",
                listOf("cantonese", "yue", "canton", "粤语", "广东话", "廣東話"),
            ),
        )
    }
}
