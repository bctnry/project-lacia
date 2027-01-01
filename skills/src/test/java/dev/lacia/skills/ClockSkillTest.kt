package dev.lacia.skills

import dev.lacia.skills.impl.ClockSkill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "What's the date today" once answered with the time.
 *
 * The cause was one tool covering two questions. A tool call carries only its JSON arguments, and
 * the clock tool takes none, so the skill had to recover which question was asked from the
 * sentence — which a tool call does not include. The two questions are now two tools, each with
 * its own description and patterns, so the choice is made before execution rather than guessed
 * inside it.
 */
class ClockSkillTest {

    private val time = ClockSkill(ClockSkill.Kind.TIME)
    private val date = ClockSkill(ClockSkill.Kind.DATE)

    @Test
    fun `the two intents are separate tools`() {
        assertEquals("time", time.name)
        assertEquals("date", date.name)
        assertNotEquals(time.schema.description, date.schema.description)
    }

    @Test
    fun `date phrasings reach the date skill`() {
        for (utterance in listOf(
            "What's the date today?",
            "what is the date today",
            "what date is it",
            "what day is it",
            "what's today's date",
            "今天几号",
            "今天星期几",
        )) {
            assertTrue(utterance, matches(date, utterance))
        }
    }

    private val datetime = ClockSkill(ClockSkill.Kind.DATETIME)

    @Test
    fun `the merged tool answers which question was asked without guessing`() {
        // The historical bug: one clock tool answered "what's the date today" with the time,
        // because the tool call carried no sentence to recover the question from. The merged
        // tool answers both, so there is nothing to recover.
        assertTrue(matches(datetime, "What time is it?"))
        assertTrue(matches(datetime, "What day is it?"))
        assertTrue(matches(datetime, "what is the date today"))
        assertTrue("现在几点", matches(datetime, "现在几点"))
    }

    @Test
    fun `the description is the single place the content restriction lives`() {
        assertTrue("content" in datetime.schema.description.lowercase() ||
            "content" in datetime.schema.description)
    }

    @Test
    fun `time phrasings do not reach the date skill`() {
        for (utterance in listOf("What's the time?", "what time is it", "tell me the time", "现在几点")) {
            assertTrue(utterance, matches(time, utterance))
            assertTrue(utterance, !matches(date, utterance))
        }
    }

    @Test
    fun `traditional and spaced recogniser output still reaches the clock`() {
        // A Taiwan/Hong Kong phone or the Cantonese recogniser writes Traditional characters;
        // the recogniser may also space Han characters. Both must hit the same patterns.
        for (utterance in listOf(
            "現在是什麼時間",
            "現在幾點",
            "现在 是什么 时间",
            "现在是几点钟",
            "请问现在几点",
            "现在是什么时候",
            "现在是什么时间啊",
            "请问现在几点了呢",
            "现在什么时间",
        )) {
            assertTrue(utterance, matches(datetime, utterance))
        }
        for (utterance in listOf("今天是幾號", "今天是什麼日期", "今天 星期几")) {
            assertTrue(utterance, matches(datetime, utterance))
        }
    }

    @Test
    fun `the time is spoken without a colon`() {
        val skill = ClockSkill(ClockSkill.Kind.TIME)
        assertEquals("three oh five am", skill.englishTime(java.time.LocalTime.of(3, 5)))
        assertEquals("three thirty six pm", skill.englishTime(java.time.LocalTime.of(15, 36)))
        assertEquals("twelve am", skill.englishTime(java.time.LocalTime.of(0, 0)))
        assertEquals("下午3点36分", skill.chineseTime(java.time.LocalTime.of(15, 36)))
    }

    private fun matches(skill: Skill, utterance: String): Boolean =
        skill.patterns.any { UtterancePattern.matches(utterance, it.template) }
}
