package dev.lacia.skills

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * These run on the JVM with no device and no model, which is the point: utterance parsing is
 * the part of the fast path that breaks most often, and it should never require an emulator to
 * test.
 */
class UtterancePatternTest {

    private val timerPattern = UtterancePattern("set a timer for {duration:duration}")

    @Test
    fun `matches digits and units`() {
        val args = timerPattern.match("Set a timer for 5 minutes.")
        assertNotNull(args)
        assertEquals(300_000L, args!!.durationMs("duration")!!)
    }

    @Test
    fun `matches compound durations`() {
        val args = timerPattern.match("set a timer for 1 hour 30 minutes")
        assertNotNull(args)
        assertEquals(5_400_000L, args!!.durationMs("duration")!!)
    }

    @Test
    fun `matches abbreviated units`() {
        val args = timerPattern.match("set a timer for 90s")
        assertNotNull(args)
        assertEquals(90_000L, args!!.durationMs("duration")!!)
    }

    @Test
    fun `matches spoken numbers`() {
        val args = timerPattern.match("set a timer for five minutes")
        assertNotNull(args)
        assertEquals(300_000L, args!!.durationMs("duration")!!)
    }

    @Test
    fun `matches compound spoken numbers`() {
        val args = timerPattern.match("set a timer for twenty five minutes")
        assertNotNull(args)
        assertEquals(1_500_000L, args!!.durationMs("duration")!!)
    }

    @Test
    fun `matches half an hour`() {
        val args = timerPattern.match("set a timer for half an hour")
        assertNotNull(args)
        assertEquals(1_800_000L, args!!.durationMs("duration")!!)
    }

    @Test
    fun `rejects unrelated utterances`() {
        assertNull(timerPattern.match("what time is it"))
    }

    @Test
    fun `rejects unparseable duration`() {
        assertNull(timerPattern.match("set a timer for apples"))
    }

    @Test
    fun `handles mid sentence slots`() {
        val pattern = UtterancePattern("set a {duration:duration} timer")
        val args = pattern.match("set a 10 minute timer")
        assertNotNull(args)
        assertEquals(600_000L, args!!.durationMs("duration")!!)
    }

    @Test
    fun `normalises apostrophes and punctuation`() {
        val pattern = UtterancePattern("what's the time")
        assertNotNull(pattern.match("What's the time?"))
        assertNotNull(pattern.match("what s the time"))
    }

    @Test
    fun `registry prefers earlier skills`() {
        val registry = SkillRegistry(
            listOf(
                ClockSkillStub,
                UtterancePatternCatchAllStub,
            ),
        )
        val match = registry.fastMatch("what time is it")
        assertEquals("clock", match?.skill?.name)
    }

    private object ClockSkillStub : Skill {
        override val name = "clock"
        override val patterns = listOf(UtterancePattern("what time is it"))
        override val schema = ToolSchema("stub")
        override suspend fun execute(args: Args, ctx: SkillContext): SkillResult =
            SkillResult.Silent()
    }

    private object UtterancePatternCatchAllStub : Skill {
        override val name = "catch-all"
        override val patterns = listOf(UtterancePattern("{text:text}"))
        override val schema = ToolSchema("stub")
        override suspend fun execute(args: Args, ctx: SkillContext): SkillResult =
            SkillResult.Silent()
    }
}
