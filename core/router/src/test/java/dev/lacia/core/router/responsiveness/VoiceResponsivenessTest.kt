package dev.lacia.core.router.responsiveness

import android.content.ContextWrapper
import dev.lacia.core.common.Phrases
import dev.lacia.core.common.SpeechLog
import dev.lacia.core.router.phone.PhoneUseSkill
import dev.lacia.core.tts.RecordedSynthesizer
import dev.lacia.skills.Args
import dev.lacia.skills.SkillContext
import dev.lacia.skills.SkillResult
import dev.lacia.skills.UtteranceMailbox
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The voice-responsiveness evaluation suite.
 *
 * It drives the real [PhoneUseSkill] loop with a scripted model, a fake phone and the production
 * speech chokepoint ([RecordedSynthesizer] over a clock-driven synthesizer), then grades the
 * speech against `RESPONSE_PROTOTYPE_V1.txt`: an acknowledgement before work, a report before the
 * first action, failure and silence coverage at a sane pace, task-aware status lines, a stop
 * acknowledged, language that follows the user — and whether the lines are recorded.
 *
 * The skill takes its cadence clock as a constructor parameter, which is what makes this
 * gradeable without sleeping: one model call and one device action cost simulated seconds.
 *
 * The wake acknowledgement lives in `AssistantEngine.listenOnce` and needs the ASR pipeline; the
 * suite records that as a NOTE instead of pretending to cover it.
 *
 * Run it with `scripts/voice-responsiveness.sh`; the scorecard lands in
 * `core/router/build/reports/voice-responsiveness.txt`.
 */
class VoiceResponsivenessTest {

    private class Scene(
        val goal: String,
        val maxSteps: Int,
        val clock: SimulatedClock,
        val phone: ScriptedPhone,
        val llm: ScriptedLlm,
        val recorder: SpeechRecorder,
    ) {
        lateinit var result: SkillResult
        val artifact = ArrayList<SpeechLog.Line>()
    }

    private fun scene(
        goal: String,
        replies: List<String>,
        maxSteps: Int = 20,
        configure: (ScriptedPhone) -> Unit = {},
    ): Scene {
        val clock = SimulatedClock()
        val phone = ScriptedPhone(clock).also(configure)
        return Scene(
            goal = goal,
            maxSteps = maxSteps,
            clock = clock,
            phone = phone,
            llm = ScriptedLlm(clock, replies),
            recorder = SpeechRecorder(clock),
        )
    }

    private suspend fun play(scene: Scene, mailbox: UtteranceMailbox? = null) {
        val skill = PhoneUseSkill(
            llmProvider = { scene.llm },
            phone = scene.phone,
            maxSteps = scene.maxSteps,
            now = { scene.clock.nowMs() },
        )
        val synthesizer = RecordedSynthesizer(ClockSynthesizer(scene.clock, scene.recorder))

        SpeechLog.sink = SpeechLog.Sink { line -> scene.artifact.add(line) }
        SpeechLog.turnTag = "test-turn"
        try {
            val ctx = SkillContext(
                appContext = ContextWrapper(null),
                speak = { synthesizer.speak(it) },
                phrases = Phrases.forText(scene.goal),
                utterances = mailbox,
            )
            scene.result = skill.execute(
                Args(mapOf("request" to scene.goal), utterance = scene.goal),
                ctx,
            )
            // The voice path speaks a Spoken outcome after the skill returns; the benchmark path
            // only records it (as the unspoken terminal line the artifact check below looks for).
            val result = scene.result
            if (result is SkillResult.Spoken) synthesizer.speak(result.text)
        } finally {
            SpeechLog.sink = null
            SpeechLog.turnTag = null
        }
    }

    @Test
    fun `voice responsiveness suite`() = runTest {
        val rubric = Rubric(File("build/reports/voice-responsiveness.txt"))
        val goal = "Find hotels in Yinchuan on Ctrip."
        val doneProof = """{"action":"done","reply":"I found the hotels.","proof":"Step"}"""

        // 1. Acknowledgement and report-before-acting.
        val ack = scene(
            goal = goal,
            replies = listOf(
                """{"action":"open","app":"Chrome"}""",
                """{"action":"tap","x":540,"y":1200}""",
                doneProof,
            ),
        )
        play(ack)
        val opening = Phrases.english.openingApp("Chrome")
        rubric.check(
            "first line is the pre-task acknowledgement",
            ack.recorder.texts.firstOrNull() == Phrases.english.workingOnIt(),
            "said=${ack.recorder.texts.take(2)}",
        )
        rubric.check(
            "an app open is announced",
            ack.recorder.texts.contains(opening),
            "said=${ack.recorder.texts}",
        )
        val openAction = ack.phone.actions.firstOrNull { it.kind == "openApp" }
        val openSpeech = ack.recorder.speech.firstOrNull { it.text == opening }
        rubric.check(
            "the announcement precedes the action it describes",
            openSpeech != null && openAction != null && openSpeech.atMs <= openAction.atMs,
            "speech=${openSpeech?.atMs} action=${openAction?.atMs}",
        )
        rubric.check(
            "a spoken outcome is the last line in the voice path",
            ack.result is SkillResult.Spoken &&
                ack.recorder.texts.lastOrNull() == (ack.result as SkillResult.Spoken).text,
            "result=${ack.result}",
        )

        // 2. A failed action is reported at a pace that allows it, and the chatter stays bounded.
        val failure = scene(
            goal = goal,
            replies = listOf(
                """{"action":"tap","x":540,"y":1200}""",
                """{"action":"tap","x":540,"y":1200}""",
                """{"action":"tap","x":540,"y":1200}""",
                """{"action":"done","reply":"Done.","proof":"Home"}""",
            ),
        ) { phone -> phone.tapResults.addAll(listOf(false, false, false)) }
        play(failure)
        val retries = failure.recorder.texts.count { it == Phrases.english.tryingAnotherWay() }
        rubric.check(
            "a failed action is reported",
            retries >= 1,
            "retries=$retries said=${failure.recorder.texts}",
        )
        rubric.check(
            "failure chatter stays capped",
            retries <= 2,
            "retries=$retries (MILESTONE_LINES=2)",
        )

        // 3. Silence is covered: a long stretch without lines gets status reports.
        val taps = (1..12).map { """{"action":"tap","x":${100 + it},"y":1200}""" }
        val longRun = scene(
            goal = goal,
            replies = listOf("""{"action":"open","app":"Chrome"}""") + taps + doneProof,
            maxSteps = 30,
        )
        play(longRun)
        val lines = longRun.recorder.speech
        val maxGap = lines.zipWithNext { first, second -> second.atMs - first.atMs }.maxOrNull() ?: 0L
        rubric.check(
            "silence while working is covered within the cadence budget",
            maxGap <= 40_000,
            "maxGap=${maxGap}ms lines=${lines.size}",
        )
        rubric.check(
            "a long task says more than its opening",
            lines.size >= 4,
            "lines=${lines.size} ${lines.map { it.text }}",
        )

        // 4. Task-aware content: a model-supplied status is voiced at the next allowed slot.
        val say = scene(
            goal = goal,
            replies = listOf(
                """{"action":"open","app":"Chrome"}""",
                """{"action":"say","text":"I have the list of hotels in front of me."}""",
                doneProof,
            ),
        )
        play(say)
        rubric.check(
            "a model-supplied status line is spoken",
            say.recorder.texts.any { it.contains("list of hotels", true) },
            "said=${say.recorder.texts}",
        )

        // 5. A primitive's result is speakable content, not only a note for the model.
        val resultLine = scene(
            goal = goal,
            replies = listOf(
                """{"action":"open","app":"Chrome"}""",
                """{"action":"sms_send","to":"15551234567","text":"hello"}""",
                doneProof,
            ),
        )
        play(resultLine)
        rubric.check(
            "a primitive result is spoken as a status line",
            resultLine.recorder.texts.any { it.contains("SMS sent", true) },
            "said=${resultLine.recorder.speech.map { "${it.text}@${it.atMs}" }} " +
                "actions=${resultLine.phone.actions.map { "${it.kind}@${it.atMs}" }}",
        )

        // 6. Stop is heard, acknowledged out loud, and the work ends.
        val mailbox = UtteranceMailbox()
        val cancel = scene(
            goal = goal,
            replies = listOf(
                """{"action":"open","app":"Chrome"}""",
                """{"action":"tap","x":540,"y":1200}""",
                """{"action":"tap","x":540,"y":1200}""",
                doneProof,
            ),
        ) { phone ->
            phone.afterAction = { kind -> if (kind == "tap") mailbox.put("stop") }
        }
        play(cancel, mailbox)
        rubric.check(
            "a stop utterance is acknowledged out loud",
            cancel.recorder.texts.contains(Phrases.english.cancelled()),
            "said=${cancel.recorder.texts}",
        )
        rubric.check(
            "the run ends silently at the stop (the line was already spoken)",
            cancel.result is SkillResult.Silent,
            "result=${cancel.result}",
        )
        val tapsAfterCancel = cancel.phone.actions.count { it.kind == "tap" }
        val cancelledSpeech = cancel.recorder.speech.lastOrNull { it.text == Phrases.english.cancelled() }
        rubric.check(
            "no action follows the stop",
            cancelledSpeech != null &&
                cancel.phone.actions.none { it.atMs > cancelledSpeech.atMs },
            "taps=$tapsAfterCancel lastAction=${cancel.phone.actions.lastOrNull()?.atMs} " +
                "cancelledAt=${cancelledSpeech?.atMs}",
        )

        // 7. Language follows the utterance.
        val chinese = scene(
            goal = "帮我在携程上找一下银川的酒店。",
            replies = listOf(
                """{"action":"open","app":"Chrome"}""",
                """{"action":"done","reply":"找到了。","proof":"Step"}""",
            ),
        )
        play(chinese)
        rubric.check(
            "the acknowledgement follows the utterance's language",
            chinese.recorder.texts.firstOrNull() == Phrases.chinese.workingOnIt(),
            "said=${chinese.recorder.texts.take(1)}",
        )

        // 8. Observability: the artifact records voiced lines and the terminal decision.
        val voiced = ack.artifact.filter { it.spoken && !it.episode.isNullOrBlank() }
        rubric.check(
            "spoken lines are recorded with the running episode",
            voiced.isNotEmpty() && voiced.map { it.text }.contains(Phrases.english.workingOnIt()),
            "lines=${voiced.map { it.text }} episodes=${voiced.map { it.episode }.distinct()}",
        )
        val terminal = ack.artifact.lastOrNull { !it.spoken }
        rubric.check(
            "the terminal report is recorded as an unspoken line",
            terminal != null && terminal.text.contains("hotels") && !terminal.episode.isNullOrBlank(),
            "terminal=${terminal?.text} episode=${terminal?.episode}",
        )
        rubric.check(
            "every recorded line carries the turn tag",
            ack.artifact.isNotEmpty() && ack.artifact.all { it.turn == "test-turn" },
            "turns=${ack.artifact.map { it.turn }.distinct()}",
        )

        // 9. Wake acknowledgement belongs to the voice pipeline, not this skill.
        rubric.note(
            "wake ack (voice path)",
            "not covered here: it lives in AssistantEngine.listenOnce and needs the ASR stack; " +
                "the strings are Phrases.wakeAck() — \"Yes?\" / \"在，什么事？\"",
        )

        val healthy = rubric.finish()
        assertTrue(
            "unexpected responsiveness regressions — see " +
                "core/router/build/reports/voice-responsiveness.txt",
            healthy,
        )
    }
}
