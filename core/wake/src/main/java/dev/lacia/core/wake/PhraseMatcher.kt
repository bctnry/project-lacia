package dev.lacia.core.wake

import kotlin.math.max

/**
 * Decides whether a transcript contains the phrase the user enrolled.
 *
 * The wake word is a set of strings — the transcripts the recogniser produced when the user said
 * their phrase three times during enrollment. At runtime the same recogniser transcribes every
 * short utterance, and this object asks how far that transcript is from any of those strings.
 *
 * Three decisions are worth explaining, because each one is easy to get wrong and the wrong
 * version produces a wake word that either never fires or fires at the television.
 *
 * **Distance is measured over a sliding window, not the whole transcript.** People do not always
 * stop after the wake phrase; "hey marvin what time is it" is one utterance. Comparing a whole
 * sentence to a two-word phrase would reject it for the extra words, so the window slides over
 * spans of about the phrase's length and keeps the closest match.
 *
 * **A differing word is only forgiven if it sounds similar.** Counting "martin" as one step away
 * from "marvin" is the whole point: that is the mishearing the user enrolled against. Counting
 * "darling" as one step away too is how a wake word starts firing at "hey darling" and at "hey
 * look at this". So a substitution costs one step when the two words share most of their letters,
 * and two steps — out of a budget of one — when they do not. Chinese has no spaces to split on, so
 * its characters are the units and any single character may differ once the phrase is long enough
 * to afford it.
 *
 * **The window may not be much shorter than the phrase.** A two-word phrase matched against a
 * one-word window is how "hey" alone would wake the phone, and "hey" alone is said constantly.
 * Phrases of three or more units allow one unit to go missing; shorter ones do not.
 *
 * **The recogniser writes the same sounds in more than one script, and that costs nothing.**
 * SenseVoice picks a language per utterance, so one spoken "hey marvin" can arrive as
 * `Hey, Marvin.`, as `hey马vin.` or as `嘿y马vin。` — the Chinese decode splits the same syllables
 * into characters plus fragments. Comparing spellings would put those decodes several edits away
 * every time the language flips. So the edit distance gains one operation: a consecutive *run* of
 * heard units that contains at least one CJK character may together cover one phrase unit when
 * their romanised spellings agree (`嘿y` → "heiy" ≈ "hey", `马vin` → "mavin" ≈ "marvin"),
 * free of charge. The same rule runs in reverse for phrases enrolled in Chinese and heard in
 * Latin script. It is free rather than one-step because language flipping rewrites *every*
 * syllable at once, which a one-word budget would never absorb. Without a CJK character in the
 * run the operation never applies, so ordinary Latin speech is untouched by it.
 *
 * Free merging alone could let a *fragment* of the phrase — `嘿y` on its own — pass with the
 * rest of the word counted as "one missing word". The sound-length guard closes that: a matching
 * span must carry at least [MIN_SPAN_RATIO] of the phrase's romanised length, so merges can
 * only rewrite how the same overall sounds are spelled, not spend them on half a phrase.
 *
 * Romanisation is supplied by [romanizer]; without one (or on an ICU without the rules) this
 * degrades to the pre-script-variance behaviour, because raw CJK characters never compare
 * similar to Latin spellings.
 */
object PhraseMatcher {

    /**
     * Turns text into a sound spelling so that `嘿` and "he[?]" can meet halfway: Han characters
     * become pinyin, kana and hangul become their romanisations, accents are folded. A no-op by
     * default; the app installs the ICU-backed implementation at start-up. The matcher is pure
     * Kotlin and must not depend on a platform, so this seam stays here.
     */
    fun interface Romanizer {
        fun romanize(text: String): String
    }

    /** Identity fallback: without it, cross-script runs never compare as the same sounds. */
    @Volatile
    var romanizer: Romanizer = Romanizer { it }

    /**
     * How far apart a transcript and a phrase may be before they stop counting as the same thing.
     *
     * A phrase of one word gets no slack: any single-word slack would match a large part of
     * everyday speech. Two English words may differ by one similar-sounding word, which is what
     * makes "hey martin" wake a phone enrolled on "hey marvin". A Chinese phrase needs four
     * characters before it gets the same, because four characters carry roughly the evidence of
     * two English words.
     */
    fun toleranceFor(phrase: String): Int {
        val units = units(phrase)
        if (isCjkPhrase(phrase)) return if (units.size >= 4) 1 else 0
        return if (units.size >= 2) 1 else 0
    }

    /** True when the transcript contains any of the enrolled variants closely enough. */
    fun matches(transcript: String, phrases: List<String>, tolerance: Int): Boolean =
        closestDistance(transcript, phrases) <= tolerance

    /** Smallest distance between the transcript and any enrolled variant; [NO_MATCH] if none. */
    fun closestDistance(transcript: String, phrases: List<String>): Int {
        var best = NO_MATCH
        for (phrase in phrases) {
            val distance = bestDistance(transcript, phrase)
            if (distance < best) best = distance
            if (best == 0) return 0
        }
        return best
    }

    /** Smallest edit distance between [phrase] and any contiguous span of [transcript]. */
    fun bestDistance(transcript: String, phrase: String): Int {
        val wanted = units(phrase)
        val heard = units(transcript)
        if (wanted.isEmpty() || heard.isEmpty()) return NO_MATCH

        val wantedRomanised = romanisedLength(wanted)

        var best = NO_MATCH
        val shortest = if (wanted.size >= 3) wanted.size - 1 else wanted.size
        val longest = wanted.size + WINDOW_SLACK
        for (size in shortest..longest) {
            if (size > heard.size) break
            for (start in 0..(heard.size - size)) {
                val span = heard.subList(start, start + size)
                // The sound-length guard: only spans that carry (roughly) the phrase's own amount
                // of sound may use the cross-script merge. Applied just to spans containing CJK
                // units — a Latin span's length is already bounded by the unit-count window.
                if (containsCjkUnit(span) &&
                    romanisedLength(span).toDouble() / wantedRomanised !in MIN_SPAN_RATIO..MAX_SPAN_RATIO
                ) {
                    continue
                }
                val distance = distance(span, wanted)
                if (distance < best) best = distance
                // Distance cannot go below zero, so this is the best possible answer.
                if (best == 0) return 0
            }
        }
        return best
    }

    /**
     * Splits text into the units the distance is counted in.
     *
     * Latin text splits on anything that is not a letter, digit or apostrophe, so "Hey, Marvin."
     * becomes `hey` and `marvin`. Every CJK character is a unit of its own, because there is no
     * whitespace to split on and no word boundary the recogniser marks.
     */
    fun units(text: String): List<String> {
        val result = ArrayList<String>()
        val word = StringBuilder()

        fun flush() {
            if (word.isNotEmpty()) {
                result += word.toString().lowercase()
                word.clear()
            }
        }

        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val width = Character.charCount(codePoint)
            val character = String(Character.toChars(codePoint))
            when {
                isCjk(codePoint) -> {
                    flush()
                    result += character
                }
                Character.isLetterOrDigit(codePoint) || codePoint == APOSTROPHE -> word.append(character)
                else -> flush()
            }
            index += width
        }
        flush()
        return result
    }

    /**
     * Distance over units between one heard span and the phrase, with the cross-script merge
     * operation.
     *
     * Ordinary edits: a heard unit may be dropped, a phrase unit may be missing, and one unit
     * substitutes another at [substitutionCost]. The merge: [MAX_MERGE_RUN] or fewer consecutive
     * heard units that together contain a CJK character may cover one phrase unit for nothing,
     * provided their romanised spellings say the same thing. Written as a prefix dynamic program
     * — the merge consumes several heard units at once, which a classic double loop cannot
     * express.
     */
    fun distance(a: List<String>, b: List<String>): Int {
        if (a.isEmpty()) return b.size
        if (b.isEmpty()) return a.size

        val unreachable = Int.MAX_VALUE / 4
        // dp[i][j]: cheapest way to account for heard units a[0..i) against phrase units b[0..j).
        val dp = Array(a.size + 1) { IntArray(b.size + 1) { unreachable } }
        dp[0][0] = 0

        for (i in 0..a.size) {
            for (j in 0..b.size) {
                val cost = dp[i][j]
                if (cost >= unreachable) continue

                if (i < a.size) dp[i + 1][j] = minOf(dp[i + 1][j], cost + 1)
                if (j < b.size) dp[i][j + 1] = minOf(dp[i][j + 1], cost + 1)
                if (i < a.size && j < b.size) {
                    dp[i + 1][j + 1] = minOf(dp[i + 1][j + 1], cost + substitutionCost(a[i], b[j]))
                }

                // Several heard units, one phrase unit — but only when the run carries a CJK
                // character, the signature of the recogniser splitting a word across scripts.
                // Both sides go through their sound spellings, and [soundsAgree] replaces
                // [similar] here: the blanket rule that forgives any single CJK unit must not
                // leak into the merge, or one stray character would cover a whole run for free.
                if (j < b.size) {
                    for (run in 2..MAX_MERGE_RUN) {
                        if (i + run > a.size) break
                        if (!containsCjkUnit(a.subList(i, i + run))) continue
                        val sounds = romanised(a.subList(i, i + run))
                        if (soundsAgree(sounds, romanisedUnit(b[j]))) {
                            dp[i + run][j + 1] = minOf(dp[i + run][j + 1], cost)
                        }
                    }
                }

                // The reverse: a phrase enrolled in Chinese, whose consecutive characters stand
                // for one Latin word the recogniser wrote as a single token.
                if (i < a.size) {
                    for (run in 2..MAX_MERGE_RUN) {
                        if (j + run > b.size) break
                        if (!containsCjkUnit(b.subList(j, j + run))) continue
                        val sounds = romanised(b.subList(j, j + run))
                        if (soundsAgree(romanisedUnit(a[i]), sounds)) {
                            dp[i + 1][j + run] = minOf(dp[i + 1][j + run], cost)
                        }
                    }
                }
            }
        }
        return dp[a.size][b.size]
    }

    /** True when two units are close enough by spelling to be the same word misheard. */
    fun similar(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.isEmpty() || b.isEmpty()) return false
        if (isCjkUnit(a) || isCjkUnit(b)) return true

        val longest = max(a.length, b.length)
        return 1.0 - characterDistance(a, b).toDouble() / longest >= SIMILARITY_THRESHOLD
    }

    private fun substitutionCost(a: String, b: String): Int {
        if (a == b) return 0
        return if (similar(a, b)) 1 else 2
    }

    /**
     * The [similar] rule for sound spellings, without the blanket CJK forgiveness: both sides
     * here are already romanised (or plain Latin), so a shared-letter check is the whole test.
     */
    private fun soundsAgree(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.isEmpty() || b.isEmpty()) return false
        val longest = max(a.length, b.length)
        return 1.0 - characterDistance(a, b).toDouble() / longest >= SIMILARITY_THRESHOLD
    }

    /**
     * Sound spelling of a run: each unit romanised, then joined. Romanising per unit keeps the
     * cache useful — the same characters reappear across every window of every utterance.
     */
    private fun romanised(units: List<String>): String {
        val builder = StringBuilder()
        for (unit in units) builder.append(romanisedUnit(unit))
        return builder.toString()
    }

    private fun romanisedUnit(unit: String): String {
        romanisedCache[unit]?.let { return it }
        val romanised = runCatching { romanizer.romanize(unit) }.getOrDefault(unit)
        if (romanisedCache.size > ROMANISED_CACHE_LIMIT) romanisedCache.clear()
        romanisedCache[unit] = romanised
        return romanised
    }

    private val romanisedCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Total romanised length of a unit list — the guard's measure of "how much sound". */
    private fun romanisedLength(units: List<String>): Int =
        units.sumOf { romanisedUnit(it).length }

    private fun containsCjkUnit(units: List<String>): Boolean =
        units.any { isCjkUnit(it) }

    private fun characterDistance(a: String, b: String): Int {
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)

        for (i in a.indices) {
            current[0] = i + 1
            for (j in b.indices) {
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + if (a[i] == b[j]) 0 else 1,
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }

    private fun isCjkPhrase(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            if (isCjk(codePoint)) return true
            index += Character.charCount(codePoint)
        }
        return false
    }

    private fun isCjkUnit(unit: String): Boolean {
        if (unit.isEmpty()) return false
        val codePoint = unit.codePointAt(0)
        return isCjk(codePoint) && unit.length == Character.charCount(codePoint)
    }

    private fun isCjk(codePoint: Int): Boolean =
        codePoint in 0x4E00..0x9FFF ||
            codePoint in 0x3400..0x4DBF ||
            codePoint in 0xF900..0xFAFF ||
            codePoint in 0x3040..0x30FF ||
            codePoint in 0xAC00..0xD7AF

    /** How much longer than the phrase a matching span may be. */
    private const val WINDOW_SLACK = 2

    /** Share of letters two words must have in common to be treated as the same word misheard. */
    private const val SIMILARITY_THRESHOLD = 0.6

    /** Most units one cross-script merge may glue together; a syllable is rarely more. */
    private const val MAX_MERGE_RUN = 4

    /** The romanised-unit cache keeps at most this many entries before dropping everything. */
    private const val ROMANISED_CACHE_LIMIT = 1024

    /** A merged span must still carry at least this share of the phrase's sound. */
    private const val MIN_SPAN_RATIO = 0.75

    /** And no more than this (spans are already unit-bounded, so this is slack for long words). */
    private const val MAX_SPAN_RATIO = 2.0

    private const val APOSTROPHE = '\''.code

    const val NO_MATCH = Int.MAX_VALUE
}
