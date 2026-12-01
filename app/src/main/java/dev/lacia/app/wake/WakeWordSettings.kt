package dev.lacia.app.wake

import android.content.Context
import dev.lacia.core.wake.PhraseMatcher

/**
 * Wake-word settings as chosen on the device.
 *
 * There are two detectors behind these settings, and the phrase decides which one runs:
 *
 * - No custom phrase: [dev.lacia.core.wake.TrainedHotwordDetector], a 20 KB network trained on
 *   "lacia". It costs almost nothing and was measured at no false accepts across three hours of
 *   held-out speech. It cannot listen for anything else, because a network is trained for one
 *   phrase.
 * - A custom phrase: [dev.lacia.core.wake.PhraseGateHotwordDetector], which runs the same
 *   recogniser as commands over each short utterance and compares the transcript with the
 *   phrases stored here. Any language the recogniser knows works, and no retraining is involved.
 *   It costs about a second of CPU whenever somebody speaks.
 *
 * The phrases are the transcripts produced while the user said their phrase three times, so the
 * stored text is what this device's recogniser actually hears rather than what the user typed.
 */
class WakeWordSettings(context: Context) {

    private val preferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = preferences.getBoolean(KEY_ENABLED, false)
        set(value) = preferences.edit().putBoolean(KEY_ENABLED, value).apply()

    /**
     * How sure the trained model must be before the phone wakes.
     *
     * The trade is measured, not guessed: 0.90 had no false accepts across 2.88 hours of held-out
     * speech but needs the speaker close to the microphone; 0.85 catches a phone at the distance of
     * a car mount and false-accepts about twice per hour of continuous speech. The onboarding lets
     * the user pick, because only they know whether their room is quiet.
     *
     * This has no effect on a custom phrase, whose detector has no scores to threshold; there the
     * equivalent choice is [customTolerance], which is derived from the phrase length.
     */
    var threshold: Float
        get() = preferences.getFloat(KEY_THRESHOLD, DEFAULT_THRESHOLD)
        set(value) = preferences.edit().putFloat(KEY_THRESHOLD, value).apply()

    /** Transcripts from the user's enrollment, in the order they were recorded. */
    val customPhrases: List<String>
        get() = preferences.getString(KEY_PHRASE, null)
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    val usesCustomPhrase: Boolean
        get() = customPhrases.isNotEmpty()

    /**
     * How many words (or Chinese characters) a transcript may get wrong and still count.
     *
     * Derived rather than stored: a tolerance the user could raise to two would match almost any
     * sentence, since two words out of two is no constraint at all.
     */
    val customTolerance: Int
        get() = PhraseMatcher.toleranceFor(phraseForDisplay())

    /** Replaces the wake word with what the recogniser heard during enrollment. */
    fun useCustomPhrase(phrases: List<String>) {
        val distinct = LinkedHashMap<String, String>()
        for (phrase in phrases) {
            val trimmed = phrase.trim()
            if (trimmed.isEmpty()) continue
            val key = PhraseMatcher.units(trimmed).joinToString(" ")
            if (key.isNotEmpty()) distinct.putIfAbsent(key, trimmed)
        }
        preferences.edit().putString(KEY_PHRASE, distinct.values.joinToString("\n")).apply()
    }

    /** Goes back to the built-in phrase and its trained detector. */
    fun useBuiltInPhrase() {
        preferences.edit().remove(KEY_PHRASE).apply()
    }

    /** What the notification and the setup screen show. */
    fun phraseForDisplay(): String = customPhrases.firstOrNull() ?: PHRASE

    companion object {
        private const val FILE = "lacia.wake"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_THRESHOLD = "threshold"
        private const val KEY_PHRASE = "custom-phrase"

        /** No false accepts in 2.88 h of held-out speech; needs a close microphone. */
        const val THRESHOLD_STRICT = 0.90f

        /** About 0.7 false accepts per hour of continuous speech. */
        const val THRESHOLD_BALANCED = 0.87f

        /** About 2 false accepts per hour; works with the phone across a car. */
        const val THRESHOLD_FAR_FIELD = 0.85f

        const val DEFAULT_THRESHOLD = THRESHOLD_BALANCED

        /** What the built-in detector answers to; the model was trained on the name, with and without "hey". */
        const val PHRASE = "lacia"
    }
}
