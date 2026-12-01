package dev.lacia.skills

import dev.lacia.skills.impl.TimerSkill
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Parameter extraction for sentences the intent classifier routed to a skill.
 *
 * The dangerous case is a bare number: the slot parser treats an unqualified number as seconds,
 * which is right when the template already said "timer for" and wrong when the sentence merely
 * contains a number. "Remind me at 7" must not arm a seven-second timer.
 */
class DurationInTextTest {

    @Test
    fun `finds the length in free text`() {
        assertEquals(600_000L, SlotParsers.durationInText("give me a ten minute countdown"))
        assertEquals(5_400_000L, SlotParsers.durationInText("set a timer for 1 hour 30 minutes"))
        assertEquals(45_000L, SlotParsers.durationInText("wake me up in 45 seconds"))
        assertEquals(300_000L, SlotParsers.durationInText("定个五分钟的计时"))
    }

    @Test
    fun `refuses a number with no unit`() {
        assertNull(SlotParsers.durationInText("remind me at 7"))
        assertNull(SlotParsers.durationInText("play some music"))
        assertNull(SlotParsers.durationInText("现在几点了"))
    }

    @Test
    fun `timer skill produces its argument from the sentence`() {
        val skill = TimerSkill(CoroutineScope(Dispatchers.Unconfined))
        val args = runBlocking { skill.infer("give me a ten minute countdown") }

        assertNotNull(args)
        assertEquals(600_000L, args?.durationMs("durationMs"))
        assertNull(runBlocking { skill.infer("call me at seven") })
    }
}
