package dev.lacia.core.tts

import dev.lacia.core.common.SpeechLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The response reviewer's contract: one file per episode, JSONL that parses back into the
 * recorded lines, escapes that survive quotes and newlines from model output, and lines spoken
 * outside an episode going nowhere.
 */
class FileSpeechLogSinkTest {

    private fun freshDirectory(): File =
        File(System.getProperty("java.io.tmpdir"), "speech-test-${System.nanoTime()}")

    @Test
    fun `one file per episode, lines recoverable as json`() {
        val directory = freshDirectory()
        SpeechLog.sink = FileSpeechLogSink(directory)
        try {
            SpeechLog.beginEpisode("Search hotels in Yinchuan on ctrip")
            SpeechLog.spoken(by = "synth", text = "Opening ctrip now.", durationMs = 812)
            SpeechLog.unspoken(by = "outcome", text = "failed: the phone is locked")
            SpeechLog.endEpisode()

            SpeechLog.beginEpisode("Second episode \"with quotes\"\nand a newline")
            SpeechLog.spoken(by = "synth", text = "Okay, working on it.", durationMs = 900)
            SpeechLog.endEpisode()

            val files = directory.listFiles()!!.sortedBy { it.name }
            assertEquals("one file per episode", 2, files.size)

            val first = files[0].readText().trim().lines()
            assertEquals(2, first.size)
            assertTrue(first[0].startsWith("{\"seq\":"))
            assertTrue(first[0].contains("\"spoken\":true"))
            assertTrue(first[0].contains("\"by\":\"synth\""))
            assertTrue(first[0].contains("\"episode\":\"Search hotels in Yinchuan on ctrip\""))
            assertTrue(first[1].contains("\"spoken\":false"))
            assertTrue(first[1].contains("\"outcome\""))

            // The second episode's goal carries a quote and a line break; the escaped text
            // must parse back to the original.
            val second = files[1].readText().trim()
            assertTrue(second.contains("Second episode \\\"with quotes\\\"\\nand a newline"))
            second.trim().lines().single()
        } finally {
            SpeechLog.endEpisode()
            SpeechLog.sink = null
            directory.deleteRecursively()
        }
    }

    @Test
    fun `speech outside an episode is not written`() {
        val directory = freshDirectory()
        SpeechLog.sink = FileSpeechLogSink(directory)
        try {
            SpeechLog.turnTag = "voice-outside"
            SpeechLog.spoken(by = "synth", text = "Yes?", durationMs = 300)
            assertTrue(
                "no episode open, no file either",
                directory.listFiles()?.isEmpty() ?: true,
            )
        } finally {
            SpeechLog.sink = null
            SpeechLog.turnTag = null
            directory.deleteRecursively()
        }
    }

    @Test
    fun `the file name is a safe slug of the goal`() {
        val directory = freshDirectory()
        SpeechLog.sink = FileSpeechLogSink(directory)
        try {
            SpeechLog.beginEpisode("Book: \"Room 3\" / ¥299+ — ok??")
            SpeechLog.spoken(by = "synth", text = "x", durationMs = 1)
            val file = directory.listFiles()!!.single()
            assertFalse(file.name.contains('"'))
            assertFalse(file.name.contains('/'))
            assertTrue(file.name.endsWith(".jsonl"))
        } finally {
            SpeechLog.endEpisode()
            SpeechLog.sink = null
            directory.deleteRecursively()
        }
    }
}
