package dev.lacia.core.tts

import dev.lacia.core.common.SpeechLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The observability contract: the wrapper turns every speak call into a log record with a
 * duration, attributed to the current turn and episode, and it never throws when no sink or no
 * speech engine is present.
 */
class RecordedSynthesizerTest {

    @Test
    fun `every speak becomes a spoken line with a duration`() {
        val lines = java.util.Collections.synchronizedList(mutableListOf<SpeechLog.Line>())
        SpeechLog.sink = SpeechLog.Sink { line -> lines.add(line) }
        SpeechLog.turnTag = "voice-test"
        SpeechLog.beginEpisode("test episode goal")
        try {
            val synthesizer = RecordedSynthesizer(CountingSynthesizer())
            runTestBlocking { synthesizer.speak("Opening ctrip now.") }
            assertTrue(lines.isNotEmpty())
            val line = lines.last()
            assertEquals("synth", line.by)
            assertEquals(true, line.spoken)
            assertEquals("Opening ctrip now.", line.text)
            assertTrue("duration must be recorded", line.durationMs >= 0)
            assertEquals("voice-test", line.turn)
            assertEquals("test episode goal", line.episode)
        } finally {
            SpeechLog.endEpisode()
            SpeechLog.turnTag = null
            SpeechLog.sink = null
        }
    }

    @Test
    fun `speaking without a sink does not throw`() {
        SpeechLog.sink = null
        val synthesizer = RecordedSynthesizer(CountingSynthesizer())
        runTestBlocking { synthesizer.speak("unheard") }
    }

    private fun runTestBlocking(block: suspend () -> Unit) {
        kotlinx.coroutines.runBlocking { block() }
    }

    /** A synthesiser that only counts, so the wrapper has something real to wrap. */
    private class CountingSynthesizer : Synthesizer {
        var speakCalls = 0
            private set

        override suspend fun speak(text: String) {
            speakCalls++
        }

        override fun stop() {}

        override fun release() {}
    }
}
