package dev.lacia.core.wake

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The rules in [PhraseMatcher] decide whether the phone wakes, so each one is pinned down here:
 * the mishearing that must be forgiven, the ordinary sentence that must not be, and the
 * difference between English words and Chinese characters as units.
 */
class PhraseMatcherTest {

    /**
     * A stand-in for the app's ICU romaniser, covering the characters the cross-script tests
     * use. Everything else passes through raw, like an ICU without those rules would.
     */
    private val testPinyin = mapOf(
        '嘿' to "hei",
        '马' to "ma",
        '文' to "wen",
    )

    @Before
    fun installTestRomanizer() {
        PhraseMatcher.romanizer = PhraseMatcher.Romanizer { text ->
            text.map { testPinyin[it] ?: "$it" }.joinToString("")
        }
    }

    @After
    fun resetRomanizer() {
        PhraseMatcher.romanizer = PhraseMatcher.Romanizer { it }
    }

    @Test
    fun `splits latin text on punctuation`() {
        assertEquals(listOf("hey", "marvin"), PhraseMatcher.units("Hey, Marvin."))
        assertEquals(listOf("what's", "the", "time"), PhraseMatcher.units("What's the time?"))
    }

    @Test
    fun `splits chinese into characters`() {
        assertEquals(listOf("你", "好", "小", "拉"), PhraseMatcher.units("你好，小拉"))
    }

    @Test
    fun `an exact transcript matches`() {
        assertTrue(PhraseMatcher.matches("Hey, Marvin.", listOf("hey marvin"), tolerance = 0))
    }

    @Test
    fun `the mishearing the user enrolled against is forgiven`() {
        // The recogniser rendering "marvin" as "martin" is the case this feature exists for.
        assertTrue(PhraseMatcher.matches("hey martin", listOf("hey marvin"), tolerance = 1))
        assertFalse(PhraseMatcher.matches("hey martin", listOf("hey marvin"), tolerance = 0))
    }

    @Test
    fun `a different word is not forgiven`() {
        // Both are one substitution from "hey marvin" if substitutions are counted blindly, and
        // "hey darling" is ordinary speech.
        assertFalse(PhraseMatcher.matches("hey darling", listOf("hey marvin"), tolerance = 1))
        assertFalse(PhraseMatcher.matches("hey look at this", listOf("hey marvin"), tolerance = 1))
    }

    @Test
    fun `the greeting by itself does not wake it`() {
        assertFalse(PhraseMatcher.matches("hey", listOf("hey marvin"), tolerance = 1))
    }

    @Test
    fun `the phrase is found inside a longer sentence`() {
        assertTrue(
            PhraseMatcher.matches(
                "Hey Marvin, what time is it?",
                listOf("hey marvin"),
                tolerance = 0,
            ),
        )
    }

    @Test
    fun `a chinese character may differ once the phrase is long enough`() {
        // The recogniser writes the given name with the wrong homophone: 啦 for 拉.
        assertTrue(PhraseMatcher.matches("你好小啦", listOf("你好小拉"), tolerance = 1))
    }

    @Test
    fun `a short chinese phrase gets no slack`() {
        assertEquals(0, PhraseMatcher.toleranceFor("你好"))
        // A window of the phrase still matches; a sentence that only nearly contains it does not.
        assertTrue(PhraseMatcher.matches("你好呀", listOf("你好"), tolerance = 0))
        assertFalse(PhraseMatcher.matches("你们好", listOf("你好"), tolerance = 0))
    }

    @Test
    fun `tolerance follows the length of the phrase`() {
        assertEquals(0, PhraseMatcher.toleranceFor("marvin"))
        assertEquals(1, PhraseMatcher.toleranceFor("hey marvin"))
        assertEquals(1, PhraseMatcher.toleranceFor("你好小拉"))
        assertEquals(0, PhraseMatcher.toleranceFor("你好"))
    }

    @Test
    fun `silence produces no match`() {
        assertEquals(PhraseMatcher.NO_MATCH, PhraseMatcher.bestDistance("", "hey marvin"))
        assertEquals(PhraseMatcher.NO_MATCH, PhraseMatcher.bestDistance("the", "hey marvin"))
        assertFalse(PhraseMatcher.matches("The.", listOf("hey marvin"), tolerance = 1))
    }

    @Test
    fun `any enrolled variant may match`() {
        val variants = listOf("hey marvin", "hey martin", "hey malvin")
        assertTrue(PhraseMatcher.matches("hey marvin", variants, tolerance = 0))
        assertTrue(PhraseMatcher.matches("hey martin", variants, tolerance = 0))
        assertTrue(PhraseMatcher.matches("hey malvin", variants, tolerance = 0))
        assertFalse(PhraseMatcher.matches("hey lacia", variants, tolerance = 0))
    }

    // --------------------------------------------------------------------- cross-script decodes
    // The recogniser picks a language per utterance. These are the exact transcripts the phone
    // produced for one spoken "hey marvin": SenseVoice's Chinese decode splits the syllables into
    // characters plus fragments (嘿 y 马 vin), which spelling distance alone would miss by a wide
    // margin.

    @Test
    fun `the mixed-script rendering of the same sounds still wakes it`() {
        assertTrue(PhraseMatcher.matches("嘿y马vin。", listOf("hey marvin"), tolerance = 1))
        assertTrue(PhraseMatcher.matches("hey马vin.", listOf("hey marvin"), tolerance = 1))
        // Distance zero: the sounds are the same, only the spelling changed.
        assertEquals(0, PhraseMatcher.bestDistance("嘿y马vin。", "hey marvin"))
    }

    @Test
    fun `a fragment of the phrase in the other script does not wake it`() {
        // "嘿y" is one syllable wearing two units; without the sound-length guard it would cover
        // "hey" for free and wake the phone through the one-missing-word allowance.
        assertFalse(PhraseMatcher.matches("嘿y", listOf("hey marvin"), tolerance = 1))
        assertFalse(PhraseMatcher.matches("嘿y马", listOf("hey marvin"), tolerance = 1))
        assertFalse(PhraseMatcher.matches("嘿马", listOf("hey marvin"), tolerance = 1))
    }

    @Test
    fun `an unrelated chinese sentence does not wake a latin phrase`() {
        assertFalse(PhraseMatcher.matches("你好呀小拉", listOf("hey marvin"), tolerance = 1))
    }

    @Test
    fun `chinese-script enrollment can be heard back in latin`() {
        // Enrolled as three characters; heard as Latin words spelling the same syllables
        // ("mawen" for 马文). The reverse merge binds the character run to "mawen" for free, so
        // only "hey" ≈ 嘿 costs its one substitution step.
        assertEquals(1, PhraseMatcher.bestDistance("Hey, Mawen.", "嘿马文"))
        assertTrue(PhraseMatcher.matches("Hey, Mawen.", listOf("嘿马文"), tolerance = 1))
        // One step remains, so the strict tolerance a short Chinese phrase gets still holds.
        assertFalse(PhraseMatcher.matches("Hey, Marvin.", listOf("嘿马文"), tolerance = 0))
    }
}
