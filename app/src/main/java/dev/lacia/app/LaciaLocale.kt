package dev.lacia.app

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import dev.lacia.app.onboarding.OnboardingStore
import java.util.Locale

/**
 * The per-app UI language, as chosen on the onboarding language screen (PROTOTYPE.svg page 1).
 *
 * The stored tag — "en", "ja", "ko", "zh-Hans", "zh-Hant", "yue", as the list offers them — is
 * applied by wrapping each user-facing context at its attach stage, so every string resource the
 * activity or service resolves from then on follows that language. Until a choice exists, the
 * device locales stand. Resources resolve per app rather than per device, which is what keeps a
 * Cantonese choice from flipping every other app on the phone.
 *
 * Two things are deliberately left in English: `MainActivity`, the debug harness the benchmark
 * drives by its English text (its own header says it is to be deleted), and spoken pipeline
 * wording, which follows the assistant's configured language elsewhere.
 *
 * Storage note: notification channel names are fixed the first time the channel is created, so
 * the wake-word channels keep the language of their very first creation even after the choice
 * changes; renaming a channel requires a new channel id, not a string update.
 */
object LaciaLocale {

    fun wrap(context: Context): Context {
        val tag = OnboardingStore(context).language ?: return context
        return applyTag(context, tag)
    }

    /** Wraps [context] so its resources resolve for the chosen tag, whatever the device says. */
    fun applyTag(context: Context, tag: String): Context {
        if (tag.isBlank()) return context
        val configuration = Configuration(context.resources.configuration)
        val locale = localeFor(tag)
        configuration.setLocale(locale)
        configuration.setLocales(LocaleList(locale))
        return context.createConfigurationContext(configuration)
    }

    /** The list tags of the language screen, mapped to the locales the resource folders carry. */
    private fun localeFor(tag: String): Locale = when (tag.lowercase()) {
        "zh-hans" -> Locale.Builder().setLanguage("zh").setScript("Hans").setRegion("CN").build()
        /* Taiwan: the traditional script folder. yue carries implied script too, so the plain
           "yue" tag also matches a yue-Hant-HK system locale rather than falling to any zh. */
        "zh-hant" -> Locale.Builder().setLanguage("zh").setScript("Hant").setRegion("TW").build()
        "yue" -> Locale.Builder().setLanguage("yue").setScript("Hant").setRegion("HK").build()
        else -> Locale.forLanguageTag(tag)
    }
}
