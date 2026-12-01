package dev.lacia.core.tts

/**
 * Cuts text into pieces small enough to start speaking quickly, without cutting words.
 *
 * The Mandarin model on this phone synthesises at roughly the speed it speaks, so both ends of
 * this matter: a piece that is too long delays the first sound, and pieces that are produced one at
 * a time after the previous has finished leave a silence between every sentence. The pieces are
 * therefore small (about two seconds), and the synthesiser produces them ahead of playback.
 *
 * A piece ends at sentence punctuation when there is one nearby, otherwise at a clause mark, and
 * only as a last resort in the middle of a phrase.
 */
object SpeechPieces {

    /**
     * About two and a half seconds of Mandarin.
     *
     * The model here synthesises at roughly the speed it speaks, so a piece has to be short enough
     * that the next one is ready before this one finishes playing; a 36-character piece took seven
     * seconds to synthesise against two seconds of playback, which left a five-second silence in
     * the middle of a sentence.
     */
    const val DEFAULT_MAX_CHARS = 14

    /** The opening piece, sized so the first sound arrives in about a second. */
    const val DEFAULT_FIRST_CHARS = 10

    fun of(
        text: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        firstChars: Int = DEFAULT_FIRST_CHARS,
    ): List<String> {
        val pieces = ArrayList<String>()
        var rest = text.trim()
        if (rest.isEmpty()) return pieces

        var limit = firstChars
        while (rest.isNotEmpty()) {
            if (rest.length <= limit) {
                pieces += rest
                break
            }

            val cut = cutPoint(rest, limit)
            pieces += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
            limit = maxChars
        }
        return pieces.filter { it.isNotEmpty() }
    }

    /**
     * Where to end a piece.
     *
     * Sentence punctuation wins anywhere after a short minimum; a clause mark wins once the piece
     * is at least half its limit; anything else waits for the limit. The search never goes past
     * [limit], so a piece is never longer than asked for.
     */
    private fun cutPoint(text: String, limit: Int): Int {
        val window = text.substring(0, limit)

        for (index in window.indices.reversed()) {
            val character = window[index]
            if (character in SENTENCE_ENDS && index >= MIN_SENTENCE) return index + 1
        }

        for (index in window.indices.reversed()) {
            if (window[index] in CLAUSE_ENDS && index >= limit / 2) return index + 1
        }

        return limit
    }

    private val SENTENCE_ENDS = charArrayOf('。', '！', '？', '!', '?', '；', ';', '.', '\n')
    private val CLAUSE_ENDS = charArrayOf('，', '、', '：', ',', ':', ' ')

    private const val MIN_SENTENCE = 6
}
