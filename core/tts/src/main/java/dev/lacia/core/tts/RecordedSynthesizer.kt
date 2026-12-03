package dev.lacia.core.tts

import android.util.Log
import dev.lacia.core.common.SpeechLog

/**
 * The chokepoint that makes speech observable.
 *
 * Every speak path in the app — the voice turn's replies and acks, the phone agent's milestone
 * lines, streamed replies from the router, timer announcements — funnels into one `Synthesizer`
 * instance. Wrapping that instance means there is exactly one place where "the assistant said X"
 * can be seen: each call lands in logcat as `Lacia.Speech` and in the [SpeechLog] sink with its
 * duration, its turn and its running episode.
 *
 * This exists because the milestone lines used to be invisible: the benchmark emulator runs
 * without an audio sink, the phone-agent loop had no trace markers for its speech, and nothing
 * anywhere recorded what was said. Now the recording exists even where the audio does not.
 */
class RecordedSynthesizer(private val inner: Synthesizer) : Synthesizer {

    override suspend fun warmUp() = inner.warmUp()

    override suspend fun speak(text: String) {
        val startedAt = System.currentTimeMillis()
        try {
            inner.speak(text)
        } finally {
            val durationMs = System.currentTimeMillis() - startedAt
            SpeechLog.spoken(by = "synth", text = text, durationMs = durationMs)
            Log.i(
                TAG,
                "spoke \"$text\" in $durationMs ms" +
                    "(turn ${SpeechLog.turnTag ?: "-"}, episode ${SpeechLog.currentEpisode ?: "-"})",
            )
        }
    }

    override fun stop() = inner.stop()

    override fun release() = inner.release()

    private companion object {
        private const val TAG = "Lacia.Speech"
    }
}
