package dev.lacia.core.tts

import android.util.Log
import dev.lacia.core.common.HanText
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Sends each part of a reply to the voice that can pronounce it.
 *
 * Two problems shaped this class, and both were audible:
 *
 * **A whole-reply decision was wrong.** Picking one engine from the first Chinese character sent
 * `正在打开 Spotify 播放音乐` entirely to the Mandarin model, whose lexicon has no English, so the
 * app name vanished. The reply is now cut into runs by script and each run is spoken by the voice
 * for that script.
 *
 * **Naively cutting by script produced one call per punctuation mark.** A reply listing apps —
 * `AIMP、Account Service、Adobe Acrobat、…` — became a run for `AIMP`, a run for `、`, a run for
 * `Account Service`, another `、`, and so on: around a hundred and forty synthesis calls, each with
 * its own model invocation and audio track, which took minutes to read and left the microphone
 * busy long after the answer had stopped being useful. Punctuation is now attached to the run
 * before it, and long runs are broken at clause boundaries so speech starts after the first
 * clause instead of after the whole paragraph.
 *
 * Every voice call is bounded by a deadline derived from its length: a speech engine that never
 * reports completion must not strand the turn, which is what made the assistant stop answering
 * after a long reply.
 */
class ScriptSynthesizer(
    private val latin: Synthesizer,
    private val cjk: Synthesizer,
) : Synthesizer {

    override suspend fun warmUp() {
        latin.warmUp()
        cjk.warmUp()
    }

    override suspend fun speak(text: String) {
        for ((isCjk, chunk) in chunks(text)) {
            if (chunk.isBlank()) continue
            // The bundled Mandarin lexicon is Simplified; a Traditional app name taken from the
            // phone would otherwise be out of vocabulary and swallowed.
            val prepared = if (isCjk) HanText.toSimplified(chunk) else chunk
            val deadline = deadlineFor(prepared)
            val finished = withTimeoutOrNull(deadline) {
                if (isCjk) cjk.speak(prepared) else latin.speak(prepared)
            }
            if (finished == null) {
                Log.w(TAG, "speech chunk exceeded ${deadline} ms; moving on")
                if (isCjk) cjk.stop() else latin.stop()
            }
        }
    }

    override fun stop() {
        latin.stop()
        cjk.stop()
    }

    override fun release() {
        latin.release()
        cjk.release()
    }

    /**
     * The text cut into runs by script, each labelled with the voice that should read it.
     *
     * Length is not handled here on purpose: the Mandarin engine splits its own input into pieces
     * and pipelines synthesis against playback, and splitting here would defeat that pipeline by
     * turning every piece into a separate call that must finish before the next one starts.
     */
    internal fun chunks(text: String): List<Pair<Boolean, String>> {
        val result = ArrayList<Pair<Boolean, String>>()
        for ((isCjk, run) in merge(split(text))) {
            val previous = result.lastOrNull()
            // Neighbouring runs of the same script belong in one call: four app names separated by
            // "、" are one thing to say, not four synthesis jobs.
            if (previous != null && previous.first == isCjk && previous.second.length < COALESCE_CHARS) {
                result[result.size - 1] = isCjk to previous.second + run
            } else {
                result += isCjk to run
            }
        }
        return result
    }

    /** Consecutive stretches of the same script, in order. Digits and spaces stay put. */
    private fun split(text: String): List<Pair<Boolean, String>> {
        val result = ArrayList<Pair<Boolean, String>>()
        val current = StringBuilder()
        var cjk: Boolean? = null

        fun flush() {
            if (current.isNotEmpty()) {
                result += (cjk ?: false) to current.toString()
                current.clear()
            }
        }

        for (character in text) {
            val script = when {
                character.isCjk() -> true
                character.isLetter() -> false
                else -> null
            }
            if (script != null && cjk != null && script != cjk) flush()
            if (script != null) cjk = script
            current.append(character)
        }
        flush()
        return result
    }

    /**
     * Attaches runs that are too small to be a voice call of their own to their neighbour.
     *
     * A run with no letters is punctuation: `、` between two app names is not something to
     * synthesise. It joins the previous run, and when that run is Latin its Chinese punctuation is
     * rewritten to the ASCII equivalent so the English voice pauses instead of skipping it.
     */
    private fun merge(runs: List<Pair<Boolean, String>>): List<Pair<Boolean, String>> {
        val merged = ArrayList<Pair<Boolean, String>>()

        for ((isCjk, run) in runs) {
            val previous = merged.lastOrNull()
            val punctuationOnly = run.none { it.isLetterOrDigit() }

            when {
                previous != null && punctuationOnly -> {
                    merged[merged.size - 1] = previous.first to previous.second + toAscii(run, previous.first)
                }
                previous != null && !isCjk && previous.first && run.length <= 2 -> {
                    // A stray Latin fragment ("5", "OK") inside Chinese reads better in the Chinese
                    // voice than as its own clip.
                    merged[merged.size - 1] = previous.first to previous.second + run
                }
                else -> merged += isCjk to run
            }
        }

        // Leading punctuation has nothing before it; give it to the run that follows.
        return if (merged.size >= 2 && merged.first().second.none { it.isLetterOrDigit() }) {
            listOf(merged[1].first to (merged[0].second + merged[1].second)) + merged.drop(2)
        } else {
            merged
        }
    }

    private fun toAscii(text: String, targetIsCjk: Boolean): String {
        if (targetIsCjk) return text
        return buildString {
            for (character in text) {
                append(
                    when (character) {
                        '、', '，' -> ", "
                        '。' -> ". "
                        '；' -> "; "
                        '：' -> ": "
                        else -> character
                    },
                )
            }
        }
    }

    /**
     * How long a chunk may take before the voice is considered stuck.
     *
     * Generous: synthesis on this phone runs slower than playback, and a false timeout cuts a
     * sentence in half. It only has to be shorter than "the assistant looks dead".
     */
    private fun deadlineFor(text: String): Long {
        val spoken = text.length * PER_CHARACTER_MS
        return spoken + START_ALLOWANCE_MS
    }

    private fun Char.isCjk(): Boolean =
        this in '\u3400'..'\u4DBF' || this in '\u4E00'..'\u9FFF' ||
            this in '\uF900'..'\uFAFF' || this in '\u3000'..'\u303F'

    private companion object {
        const val TAG = "Lacia.Tts"

        /** Beyond this a run starts a new call instead of being appended to the previous one. */
        const val COALESCE_CHARS = 400

        // Measured on this phone: Mandarin synthesis runs at about 0.17 s per character, close to
        // real time. The budget has to clear that comfortably, or a long reply is cut off
        // mid-sentence and the turn ends while the phone is still talking.
        const val PER_CHARACTER_MS = 300L
        const val START_ALLOWANCE_MS = 20_000L

    }
}
