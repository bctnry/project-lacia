package dev.lacia.app.wake

import android.icu.text.Transliterator
import android.util.Log
import dev.lacia.core.wake.PhraseMatcher

/**
 * Sound spellings for the wake matcher's cross-script comparisons, from the platform's ICU.
 *
 * The recogniser picks a language per utterance, so one spoken phrase arrives alternately as
 * Latin ("Hey, Marvin.") and as a Chinese decode of the same syllables ("嘿y马vin。"). The
 * matcher compares sound spellings across that flip: "Han-Latin" writes hanzi as pinyin
 * (嘿 → hei, 马 → ma), kana and hangul decompose through their own ICU rules, and "Latin-ASCII"
 * folds accented letters so pinyin's tone marks compare as plain letters.
 *
 * If a device image ships an ICU without these transforms — Android allows a trimmed ICU data
 * set — the transliterator is not created, romanisation falls back to a no-op, and the matcher
 * behaves exactly as it did before this existed. That is a quiet degradation, not a crash:
 * cross-script matching is an improvement layered on working behaviour, and a log line records
 * that it is off.
 */
object IcuRomanizer : PhraseMatcher.Romanizer {

    /**
     * Built on first use, not at class-init: `Transliterator.getInstance` pulls roughly a second
     * of ICU tables, and the app assigned this object in Application.onCreate, so every app open
     * paid that on the main thread whether any phrase was non-Latin or not. The lazy value keeps
     * this object's class-init trivial; LaciaApplication warms it on a background thread right
     * after installing it, so the cost leaves the startup path and the first wake utterance.
     */
    private val transliterator: Transliterator? by lazy {
        runCatching {
            Transliterator.getInstance("Han-Latin; Latin-ASCII; Any-Lower")
        }.onFailure {
            Log.w(TAG, "ICU transliteration unavailable; wake-phrase cross-script matching is off", it)
        }.getOrNull()
    }

    override fun romanize(text: String): String {
        // Pure-Latin units never change under these rules; skipping the call keeps the cache's
        // miss path cheap for the overwhelmingly common Latin transcript — and keeps it from
        // ever touching the lazy ICU tables at all.
        if (text.none { it.code >= 0x2E80 }) return text
        val romanizer = transliterator ?: return text
        return romanizer.transliterate(text)
    }

    private const val TAG = "Lacia.Wake"
}
