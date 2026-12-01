package dev.lacia.skills.impl

import dev.lacia.skills.Args
import dev.lacia.skills.Skill
import dev.lacia.skills.SkillContext
import dev.lacia.skills.SkillResult
import dev.lacia.skills.TimerAlarm
import dev.lacia.skills.ToolSchema
import dev.lacia.skills.UtterancePattern

/**
 * Cancels the pending countdown.
 *
 * There is one timer, so this takes no arguments and needs no identification. It exists as its own
 * skill rather than as a branch of [TimerSkill] because the two have nothing in common at the tool
 * boundary: one takes a duration, the other takes nothing and undoes it.
 */
class CancelTimerSkill(private val alarm: TimerAlarm?) : Skill {

    override val name: String = "cancel_timer"

    override val patterns: List<UtterancePattern> = listOf(
        UtterancePattern("cancel the timer"),
        UtterancePattern("cancel timer"),
        UtterancePattern("stop the timer"),
        UtterancePattern("stop timer"),
        UtterancePattern("cancel the countdown"),
        UtterancePattern("取消计时"),
        UtterancePattern("取消计时器"),
        UtterancePattern("停止计时"),
        UtterancePattern("取消闹钟"),
    )

    override val schema: ToolSchema = ToolSchema(
        description = "Cancel the running countdown timer, if there is one.",
        parameters = emptyList(),
    )

    override suspend fun execute(args: Args, ctx: SkillContext): SkillResult {
        alarm?.cancel()
        return SkillResult.Spoken(ctx.phrases.cancelled())
    }
}
