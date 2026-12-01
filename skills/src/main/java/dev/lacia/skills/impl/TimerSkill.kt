package dev.lacia.skills.impl

import dev.lacia.skills.Args
import dev.lacia.skills.Skill
import dev.lacia.skills.SkillContext
import dev.lacia.skills.SkillResult
import dev.lacia.skills.SlotParsers
import dev.lacia.skills.TimerAlarm
import dev.lacia.skills.ToolParameter
import dev.lacia.skills.ToolSchema
import dev.lacia.skills.UtterancePattern
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Countdown timer.
 *
 * Known limitation, and it is a real one: the countdown lives in a coroutine, so it dies with
 * the process. Fine for M1 latency work; wrong for a product. M2 moves this to `AlarmManager`
 * with a pending broadcast, which is the only way a timer survives Android killing your app
 * while the user watches a video.
 *
 * Patterns exist in both languages because the model is bilingual and users mix the two. Two
 * argument names are accepted for the same value: the grammar path fills `duration` (a slot
 * name, always lowercase) and the LLM tool path fills `durationMs` (a schema name), so the two
 * paths cannot silently diverge.
 */
class TimerSkill(
    private val scope: CoroutineScope,
    private val alarm: TimerAlarm? = null,
) : Skill {

    override val name: String = "timer"

    override val patterns: List<UtterancePattern> = listOf(
        // English
        UtterancePattern("set a timer for {duration:duration}"),
        UtterancePattern("set timer for {duration:duration}"),
        UtterancePattern("start a timer for {duration:duration}"),
        UtterancePattern("timer for {duration:duration}"),
        UtterancePattern("set a {duration:duration} timer"),
        // Mandarin
        UtterancePattern("设置一个{duration:duration}的计时器"),
        UtterancePattern("设置{duration:duration}的计时器"),
        UtterancePattern("定一个{duration:duration}的计时"),
        UtterancePattern("定个{duration:duration}的计时"),
        UtterancePattern("计时{duration:duration}"),
        UtterancePattern("倒计时{duration:duration}"),
    )

    override val schema: ToolSchema = ToolSchema(
        description = "Start a countdown timer that announces itself when it finishes.",
        parameters = listOf(
            "durationMs" to ToolParameter(
                type = "integer",
                description = "Timer length in milliseconds, for example 300000 for five minutes.",
            ),
        ),
    )

    /**
     * Finds the length in a sentence the classifier routed here, where no template matched.
     * "Give me a ten minute countdown" has no slot, but it does have ten minutes.
     */
    override suspend fun infer(utterance: String): Args? {
        val durationMs = SlotParsers.durationInText(utterance) ?: return null
        return Args(mapOf("durationMs" to durationMs), utterance)
    }

    override suspend fun execute(args: Args, ctx: SkillContext): SkillResult {
        val durationMs = args.durationMs("durationMs") ?: args.durationMs("duration")
            ?: return SkillResult.Failed("I need a length for that timer.")

        if (durationMs > MAX_DURATION_MS) {
            return SkillResult.Failed("That is longer than I can time. Try under a day.")
        }

        val spoken = ctx.phrases.durationText(durationMs)
        val announcement = ctx.phrases.timerDone(spoken)

        if (alarm != null) {
            // Scheduled with AlarmManager: survives the process being killed, and the receiver
            // announces it even if the app is gone.
            alarm.schedule(durationMs, announcement)
        } else {
            // Without an alarm (JVM tests, or a build without the app module) fall back to the
            // in-process countdown.
            scope.launch {
                delay(durationMs)
                runCatching { ctx.speak(announcement) }
            }
        }

        return SkillResult.Spoken(ctx.phrases.timerSet(spoken))
    }

    private companion object {
        const val MAX_DURATION_MS = 24 * 60 * 60 * 1_000L
    }
}
