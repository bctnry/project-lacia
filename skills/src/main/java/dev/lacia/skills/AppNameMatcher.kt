package dev.lacia.skills

/**
 * Matches what the recogniser heard against the app names installed on the phone.
 *
 * Speech recognition is weak on proper nouns: the log from this device shows "Chrome" arriving as
 * `chrom`, "Bible" as `the Bibleible`, and "KOReader" as `k reader`. Exact-name matching turns each
 * of those into a failure, so the comparison here is deliberately forgiving — prefix, containment,
 * token overlap, and edit distance — with a floor that still refuses a one-letter query.
 *
 * Pure Kotlin so the ranking can be tested without an Android device.
 */
object AppNameMatcher {

    data class Candidate(val label: String, val packageName: String)

    data class Match(val candidate: Candidate, val score: Double)

    /** At or above this the app is launched without asking. */
    const val CONFIDENT_SCORE = 0.86

    /** Below this there is nothing worth offering; the user is asked which app they meant. */
    const val ASK_SCORE = 0.5

    /** Shorter queries match half the phone ("b" is a prefix of "Bible" and "Bluesky"). */
    private const val MINIMUM_QUERY_LENGTH = 3

    /** Ranked candidates, best first, with everything below [ASK_SCORE] dropped. */
    fun rank(query: String, candidates: List<Candidate>): List<Match> {
        val cleaned = query.trim()
            .removePrefix("the ")
            .removeSuffix(" app")
            .trim()
        if (compact(cleaned).length < MINIMUM_QUERY_LENGTH) return emptyList()

        val matches = candidates
            .map { candidate ->
                val s = score(cleaned, candidate.label, candidate.packageName)
                Match(candidate, s)
            }
            .filter { it.score >= ASK_SCORE }
            .sortedWith(
                // A tie on score is broken by which label covered more of what was said:
                // "Simple SMS Messenger" answers "simple sms messenger" far better than "Messages"
                // does, even though both contain it.
                compareByDescending<Match> { it.score }
                    .thenByDescending { sharedLength(compact(cleaned), compact(it.candidate.label)) }
                    .thenBy { it.candidate.label.length },
            )

        // An app kind word ("stopwatch", "browser") names a kind of app, not a label: nothing on
        // the phone is called "stopwatch", but the Clock app runs one. When the direct match is
        // not confident, rank candidates against the fragments the kind stands for.
        val best = matches.firstOrNull()?.score ?: 0.0
        if (best >= CONFIDENT_SCORE) return matches

        val fragments = kindFragments(cleaned)
        if (fragments.isEmpty()) return matches

        val byKind = candidates
            .mapNotNull { candidate -> kindScore(candidate, fragments) }
            .filter { it.score >= ASK_SCORE }
            .sortedWith(compareByDescending<Match> { it.score }.thenBy { it.candidate.label.length })
        return if (byKind.isEmpty()) matches else (byKind + matches).distinctBy { it.candidate }
    }

    /**
     * Spoken names for kinds of app, mapped to label fragments that identify one.
     *
     * "Where is my stopwatch" fails against "Clock" on every similarity measure — no shared
     * prefix, no tokens, edit distance of seven — while the user plainly means that app. The
     * fragments are matched inside the compacted label, so "Simple Calendar" still answers.
     */
    private val KIND_SYNONYMS: Map<String, List<String>> = mapOf(
        "stopwatch" to listOf("clock"),
        "timer" to listOf("clock", "timer"),
        "alarm" to listOf("clock", "alarm"),
        "clock" to listOf("clock"),
        "browser" to listOf(
            "chrome", "firefox", "edge", "brave", "opera", "internet", "browser", "webview",
        ),
        "internet" to listOf("internet", "browser", "chrome", "firefox"),
        "gallery" to listOf("gallery", "photos"),
        "photos" to listOf("photos", "gallery", "picture"),
        "mail" to listOf("gmail", "mail"),
        "email" to listOf("gmail", "mail"),
        "maps" to listOf("maps", "osmand"),
        "navigation" to listOf("maps", "osmand", "navigat"),
        "notes" to listOf("note", "markor", "keep"),
        "music" to listOf("music", "audio", "player"),
        "player" to listOf("music", "player", "audio"),
        "podcast" to listOf("podcast", "audio"),
        "camera" to listOf("camera", "photo"),
        "calculator" to listOf("calculator", "calc"),
        "calendar" to listOf("calendar"),
        "contacts" to listOf("contacts", "people"),
        "dialer" to listOf("phone", "dialer"),
        "sms" to listOf("message", "sms", "messenger"),
        "messaging" to listOf("message", "sms", "messenger"),
        "texting" to listOf("message", "sms", "messenger"),
        "youtube" to listOf("youtube"),
        "store" to listOf("store", "play"),
        "files" to listOf("files", "documents"),
    )

    /** Every app kind the named query mentions, with the label fragments each kind stands for. */
    private fun kindFragments(cleaned: String): List<String> =
        cleaned.lowercase()
            .split(NON_ALPHANUMERIC)
            .flatMap { token -> KIND_SYNONYMS[token] ?: emptyList() }
            .distinct()

    private fun kindScore(candidate: Candidate, fragments: List<String>): Match? {
        val label = compact(candidate.label)
        val packageName = compact(candidate.packageName)
        val hit = fragments.maxOf { fragment ->
            when {
                label.contains(fragment) -> 0.88
                packageName.contains(fragment) -> 0.84
                else -> 0.0
            }
        }
        return if (hit > 0.0) Match(candidate, hit) else null
    }

    fun best(query: String, candidates: List<Candidate>): Match? = rank(query, candidates).firstOrNull()

    /** How many characters of the shorter string the longer one covers with the match itself. */
    internal fun sharedLength(query: String, label: String): Int {
        if (query.isEmpty() || label.isEmpty()) return 0
        return if (query.contains(label)) label.length
        else if (label.contains(query)) query.length
        else 0
    }

    /**
     * Both sides are folded to Simplified before comparison.
     *
     * The recogniser writes Simplified characters whatever the phone's language is; the labels on
     * a Hong Kong or Taiwan phone are Traditional. Without this, "計算機" and "计算机" share no
     * characters and the app is reported as missing.
     */
    private fun compact(text: String): String =
        dev.lacia.core.common.HanText.toSimplified(text).lowercase().filter { it.isLetterOrDigit() }

    private fun score(queryText: String, labelText: String, packageName: String): Double {
        val query = compact(queryText)
        val label = compact(labelText)
        if (query == label || query == compact(packageName)) return 1.0

        // A spoken name is usually the beginning of the label, or a fragment of it.
        if (label.startsWith(query) || query.startsWith(label)) return 0.9
        if (label.contains(query) || query.contains(label)) return 0.82

        // Words in a different order, or one word missing: "k reader" against "koreader".
        val queryTokens = dev.lacia.core.common.HanText.toSimplified(queryText)
            .lowercase().split(NON_ALPHANUMERIC).filter { it.isNotEmpty() }
        val labelTokens = dev.lacia.core.common.HanText.toSimplified(labelText)
            .lowercase().split(NON_ALPHANUMERIC).filter { it.isNotEmpty() }
        if (queryTokens.size > 1 && labelTokens.isNotEmpty()) {
            val shared = queryTokens.count { token -> labelTokens.any { it.contains(token) || token.contains(it) } }
            if (shared > 0) return 0.66 + 0.16 * shared / queryTokens.size
        }

        // Recognition and typing errors: a character or two off.
        val similarity = 1.0 - distance(query, label).toDouble() / maxOf(query.length, label.length)
        if (similarity >= ASK_SCORE) return similarity

        val packageSimilarity = 1.0 - distance(query, compact(packageName)).toDouble() / maxOf(query.length, compact(packageName).length)
        return if (packageSimilarity >= 0.75) packageSimilarity * 0.9 else 0.0
    }

    private val NON_ALPHANUMERIC = Regex("[^a-z0-9]+")

    /** Levenshtein, iterative with two rows. */
    internal fun distance(left: String, right: String): Int {
        if (left.isEmpty()) return right.length
        if (right.isEmpty()) return left.length

        var previous = IntArray(right.length + 1) { it }
        var current = IntArray(right.length + 1)

        for (i in 1..left.length) {
            current[0] = i
            for (j in 1..right.length) {
                val substitution = previous[j - 1] + if (left[i - 1] == right[j - 1]) 0 else 1
                current[j] = minOf(
                    current[j - 1] + 1,
                    previous[j] + 1,
                    substitution,
                )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[right.length]
    }
}
