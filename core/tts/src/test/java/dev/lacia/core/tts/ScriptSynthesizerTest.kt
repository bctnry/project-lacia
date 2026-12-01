package dev.lacia.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A reply that mixes scripts has to reach two different voices. Before this, the whole reply was
 * sent to whichever voice matched the first Chinese character, and the English words in it were
 * dropped by the Mandarin model's lexicon.
 */
class ScriptSynthesizerTest {

    private val synthesizer = ScriptSynthesizer(
        latin = NoopSynthesizer(),
        cjk = NoopSynthesizer(),
    )

    @Test
    fun `pure english is one chunk`() {
        val chunks = synthesizer.chunks("Opening Spotify.")
        assertEquals(1, chunks.size)
        assertEquals(false, chunks.single().first)
    }

    @Test
    fun `pure chinese is one chunk`() {
        val chunks = synthesizer.chunks("正在打开音乐。")
        assertEquals(1, chunks.size)
        assertEquals(true, chunks.single().first)
    }

    @Test
    fun `a list of app names is one call, not one per separator`() {
        // The reply that took minutes: every "、" was its own synthesis job.
        val list = "AIMP、Account Service、Adobe Acrobat、Audible、BlackBerry Launcher、Calculator。"
        val chunks = synthesizer.chunks(list)
        assertEquals(1, chunks.size)
        assertEquals(false, chunks.single().first)
        assertTrue(chunks.single().second.contains("AIMP, Account Service"))
    }

    @Test
    fun `length is left to the engine that can pipeline it`() {
        // Splitting here as well made every piece a separate call, so each one was synthesised
        // only after the previous had finished playing: two seconds of silence between sentences.
        val long = "这是一个很长的回答，它包含了很多内容，需要分成几段来朗读，" +
            "否则用户会等很久才能听到第一句话。"
        assertEquals(1, synthesizer.chunks(long).size)
    }

    @Test
    fun `a mixed reply is split at the script changes and keeps its order`() {
        val runs = synthesizer.chunks("正在打开 Spotify 播放音乐。")
        assertEquals(3, runs.size)
        assertEquals("正在打开 ", runs[0].second)
        assertEquals(true, runs[0].first)
        assertEquals("Spotify", runs[1].second.trim())
        assertEquals(false, runs[1].first)
        assertEquals("播放音乐。", runs[2].second.trim())
        assertEquals(true, runs[2].first)
    }

    @Test
    fun `a number inside chinese stays with the chinese run`() {
        // The Mandarin model has a number grammar; splitting "5" out would read it in English.
        val runs = synthesizer.chunks("五分钟")
        assertTrue(runs.all { it.first })
    }

    private class NoopSynthesizer : Synthesizer {
        override suspend fun warmUp() = Unit
        override suspend fun speak(text: String) = Unit
        override fun stop() = Unit
        override fun release() = Unit
    }
}
