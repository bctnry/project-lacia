package dev.lacia.app.voice

import dev.lacia.skills.Args
import dev.lacia.skills.Skill
import dev.lacia.skills.SkillContext
import dev.lacia.skills.SkillResult
import dev.lacia.skills.ToolParameter
import dev.lacia.skills.ToolSchema
import dev.lacia.skills.UtterancePattern

/**
 * 「开始声纹录制」— a spoken command that records a NEW voiceprint and stores it with this phone.
 *
 * Who may run it is decided before any skill sees the utterance: with prints enrolled, the
 * engine's voice gate only lets a matched voice through, so enrollment is self-service for the
 * phone's owners and closed to everybody else. With no prints at all the gate is off — this is
 * how the phone goes from "answers anyone" to "answers these people" in the first place, which
 * mirrors the wake screen's button.
 *
 * The voice being recorded belongs to whoever speaks during the capture windows, so the natural
 * flow is one enrolled person holding the phone while the new speaker says three utterances.
 * The new print starts WITHOUT phone control (the one exception: the phone's first print is its
 * owner by definition) — permissions are granted in the wake-word screen afterwards.
 */
class VoiceEnrollSkill(private val gate: VoiceGate) : Skill {

    override val name: String = "voice_enroll"

    override val patterns: List<UtterancePattern> = listOf(
        UtterancePattern("开始声纹录制"),
        UtterancePattern("声纹录制"),
        UtterancePattern("注册声纹"),
        UtterancePattern("录入声纹"),
        UtterancePattern("start voice enroll"),
        UtterancePattern("enroll my voice"),
        UtterancePattern("register my voice"),
    )

    override val schema: ToolSchema = ToolSchema(
        description = "Record a new voiceprint for this phone. The person speaking after the " +
            "command is the voice being recorded; ask the user for a name first.",
        parameters = listOf(
            "name" to ToolParameter(
                type = "string",
                description = "What to call the voice, if the user said one.",
                required = false,
            ),
        ),
    )

    override suspend fun execute(args: Args, ctx: SkillContext): SkillResult {
        // A typed/debug context has no capture hook: enrollment cannot happen there, and it
        // should not pretend to.
        if (ctx.recordUtterance == null) {
            ctx.speak(ctx.phrases.failed(ctx.phrases.nothingHeard()))
            return SkillResult.Silent("no capture hook in this context")
        }

        val heard = args.text("name")?.trim().orEmpty()
        val name = heard.ifEmpty { ctx.askUser(ctx.phrases.voiceEnrollAskName())?.trim().orEmpty() }
        if (name.isEmpty()) {
            ctx.speak(ctx.phrases.nothingHeard())
            return SkillResult.Silent("enrollment ended: no name")
        }

        val recordings = ArrayList<ShortArray>()
        for (n in 1..ATTEMPTS) {
            ctx.speak(ctx.phrases.voiceEnrollSay(n, ATTEMPTS))
            // One capture = the segment's 20 ms blocks; enrollment wants them concatenated.
            val blocks = ctx.recordUtterance?.invoke()
            if (blocks == null) {
                ctx.speak(ctx.phrases.nothingHeard())
                return SkillResult.Silent("enrollment ended: nobody spoke")
            }
            recordings += blocks.reduce { joined, block -> joined + block }
        }

        when (val outcome = gate.enroll(name, recordings)) {
            is VoiceGate.Enrollment.Saved ->
                ctx.speak(ctx.phrases.voiceEnrollDone(outcome.name))
            is VoiceGate.Enrollment.Failed ->
                ctx.speak(ctx.phrases.voiceEnrollFailed(outcome.reason))
        }
        return SkillResult.Silent("voice enrollment finished")
    }

    private companion object {
        /**
         * Three recordings, the same count the wake screen's button uses: enough for the print
         * to agree with itself, short enough that it tolerates a cough in between.
         */
        const val ATTEMPTS = 3
    }
}
