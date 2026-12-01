package dev.lacia.skills

import dev.lacia.core.common.Phrases
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Mandarin path, tested on the JVM without a device and without a model.
 *
 * This is where the bilingual work is easiest to get wrong and cheapest to verify: the model
 * transcribes, but everything after it is string handling, and string handling is exactly the
 * kind of thing that silently returns an empty match on Chinese text.
 */
class ChineseParsingTest {

    private val timerPattern = UtterancePattern("设置一个{duration:duration}的计时器")
    private val bareTimerPattern = UtterancePattern("计时{duration:duration}")

    private fun duration(pattern: UtterancePattern, utterance: String): Long? =
        pattern.match(utterance)?.durationMs("duration")

    @Test
    fun `digits with a chinese unit`() {
        assertEquals(300_000L, duration(timerPattern, "设置一个5分钟的计时器"))
    }

    @Test
    fun `chinese numerals`() {
        assertEquals(300_000L, duration(timerPattern, "设置一个五分钟的计时器"))
    }

    @Test
    fun `compound numerals`() {
        assertEquals(1_800_000L, duration(timerPattern, "设置一个三十分钟的计时器"))
        assertEquals(15_000L, duration(timerPattern, "设置一个十五秒的计时器"))
    }

    @Test
    fun `two is spoken as liang`() {
        assertEquals(7_200_000L, duration(timerPattern, "设置一个两小时的计时器"))
    }

    @Test
    fun `half an hour`() {
        // "设置一个" is part of the template, so the slot here is just 半小时.
        assertEquals(1_800_000L, duration(timerPattern, "设置一个半小时的计时器"))
    }

    @Test
    fun `one and a half hours`() {
        assertEquals(5_400_000L, duration(bareTimerPattern, "计时一个半小时"))
    }

    @Test
    fun `mixed digits and units`() {
        assertEquals(5_400_000L, duration(bareTimerPattern, "计时1小时30分钟"))
    }

    @Test
    fun `punctuation does not break matching`() {
        assertNotNull(timerPattern.match("设置一个五分钟的计时器。"))
        assertNotNull(timerPattern.match("设置一个五分钟的计时器！"))
    }

    @Test
    fun `unparseable duration falls through`() {
        assertNull(duration(timerPattern, "设置一个苹果的计时器"))
    }

    @Test
    fun `clock patterns match spoken forms`() {
        assertNotNull(UtterancePattern("现在几点").match("现在几点？"))
        assertNotNull(UtterancePattern("今天星期几").match("今天星期几"))
    }

    @Test
    fun `english still works after the cjk change`() {
        val english = UtterancePattern("set a timer for {duration:duration}")
        assertEquals(300_000L, english.match("Set a timer for 5 minutes.")?.durationMs("duration"))
        assertNotNull(UtterancePattern("what's the time").match("What's the time?"))
    }

    @Test
    fun `reply language follows the utterance`() {
        assertEquals("zh", Phrases.forText("设置一个五分钟的计时器").languageTag)
        assertEquals("en", Phrases.forText("set a timer for five minutes").languageTag)
    }

    @Test
    fun `duration text is localised`() {
        assertEquals("5 minutes", Phrases.english.durationText(300_000))
        assertEquals("5分钟", Phrases.chinese.durationText(300_000))
        assertEquals("1小时30分钟", Phrases.chinese.durationText(5_400_000))
    }

    @Test
    fun `chinese numerals cover the spoken range`() {
        assertEquals(5, SlotParsers.chineseNumber("五"))
        assertEquals(15, SlotParsers.chineseNumber("十五"))
        assertEquals(30, SlotParsers.chineseNumber("三十"))
        assertEquals(120, SlotParsers.chineseNumber("一百二十"))
        assertEquals(2, SlotParsers.chineseNumber("两"))
        assertNull(SlotParsers.chineseNumber("苹果"))
    }
}
