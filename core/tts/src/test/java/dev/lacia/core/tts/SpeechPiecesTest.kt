package dev.lacia.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pieces are what the Mandarin engine queues: the first one is short so sound starts quickly, the
 * rest are about two seconds, and every piece ends at punctuation rather than in the middle of a
 * word.
 */
class SpeechPiecesTest {

    @Test
    fun `empty text makes no pieces`() {
        assertTrue(SpeechPieces.of("").isEmpty())
    }

    @Test
    fun `short text is one piece`() {
        assertEquals(listOf("你好。"), SpeechPieces.of("你好。"))
    }

    @Test
    fun `the first piece is shorter than the rest`() {
        val text = "这是一个很长的回答，它包含了很多内容，需要分成几段来朗读，" +
            "否则用户会等很久才能听到第一句话，而且每一段都应该在逗号处断开，这样才连贯。"
        val pieces = SpeechPieces.of(text, maxChars = 40, firstChars = 10)
        assertTrue("first piece too long: ${pieces.first()}", pieces.first().length <= 10)
        assertTrue("expected several pieces, got ${pieces.size}", pieces.size >= 3)
    }

    @Test
    fun `no piece is longer than the limit`() {
        val text = "这是一个很长的回答，它包含了很多内容，需要分成几段来朗读，" +
            "否则用户会等很久才能听到第一句话，而且每一段都应该在逗号处断开。"
        val pieces = SpeechPieces.of(text, maxChars = 40, firstChars = 10)
        assertTrue(pieces.all { it.length <= 40 })
    }

    @Test
    fun `pieces are cut at punctuation when there is some`() {
        val text = "第一句话在这里结束。第二句话在这里结束。第三句话也在这里结束。"
        val pieces = SpeechPieces.of(text, maxChars = 40, firstChars = 40)
        assertTrue(pieces.all { it.endsWith("。") })
    }

    @Test
    fun `the text survives the split`() {
        val text = "这是一个很长的回答，它包含了很多内容，需要分成几段来朗读，否则用户会等很久。"
        val joined = SpeechPieces.of(text, maxChars = 40, firstChars = 10).joinToString("")
        assertEquals(text.replace(" ", ""), joined.replace(" ", ""))
    }
}
