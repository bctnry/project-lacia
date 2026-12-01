package dev.lacia.core.router

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The classifier's numbers have to match the training run exactly, because a mismatched hash or
 * n-gram boundary would look plausible and quietly misroute sentences. `intent-parity.json` holds
 * five sentences and the probabilities the exported weights produce in Python.
 */
class IntentClassifierTest {

    private val classifier = IntentClassifier(resource("lacia-intents.bin"))

    @Test
    fun `matches the training scores`() {
        val parity = JSONArray(resource("intent-parity.json").decodeToString())

        for (index in 0 until parity.length()) {
            val entry = parity.getJSONObject(index)
            val text = entry.getString("text")
            val expected = entry.getJSONArray("scores")
            val actual = classifier.scores(text)

            assertEquals(expected.length(), actual.size)
            for (position in actual.indices) {
                assertEquals(
                    "$text at $position",
                    expected.getDouble(position),
                    actual[position].toDouble(),
                    2e-3,
                )
            }
        }
    }

    @Test
    fun `classifies phrasings the grammar does not know`() {
        assertEquals("time", classifier.classify("could you tell me the time please").label)
        assertEquals("date", classifier.classify("what's today's date").label)
        assertEquals("timer", classifier.classify("give me a ten minute countdown").label)
        assertEquals("time", classifier.classify("现在几点了").label)
    }

    @Test
    fun `does not force an unanswerable request into a skill`() {
        assertEquals("other", classifier.classify("play some music").label)
    }

    private fun resource(name: String): ByteArray {
        val stream = checkNotNull(javaClass.getResourceAsStream("/$name")) { "missing $name" }
        return stream.use { it.readBytes() }
    }
}
