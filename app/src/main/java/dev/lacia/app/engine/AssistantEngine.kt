package dev.lacia.app.engine

import android.Manifest
import android.content.Context
import androidx.annotation.RequiresPermission
import dev.lacia.core.asr.AsrEvent
import dev.lacia.core.asr.Transcriber
import dev.lacia.core.audio.AudioCapture
import dev.lacia.core.audio.VadSegmenter
import dev.lacia.core.audio.VoiceActivityDetector
import dev.lacia.core.common.Phrases
import dev.lacia.core.common.PipelineEvent
import dev.lacia.core.common.SpeechLog
import dev.lacia.core.common.TurnTrace
import dev.lacia.core.router.Conversation
import dev.lacia.core.router.Outcome
import dev.lacia.core.tts.Synthesizer
import dev.lacia.skills.SkillContext
import dev.lacia.skills.UtteranceMailbox
import dev.lacia.app.onboarding.OnboardingStore
import dev.lacia.app.wake.WakeWordService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One turn, end to end: mic open, segment, transcribe, route, speak.
 *
 * This is the integration seam. Everything above it is Android plumbing (services, sessions,
 * permissions) and everything below it is a replaceable component. When something feels slow or
 * wrong, this is the file that shows which stage is responsible, because it owns the trace.
 *
 * Turn shape, and why it is sequential rather than concurrent:
 *
 * - VAD runs to completion first, so we know where the utterance starts and ends before asking
 *   for a transcript. That costs the endpoint tail but buys a clean single-source-of-truth for
 *   endpointing.
 * - ASR then runs over the buffered audio. Streaming partials during VAD needs both consumers
 *   fed from a shared channel and is the M1.5 upgrade.
 *
 * The reply language follows a user lock when one is set ([phrasesFor]); without a lock it is
 * decided from the transcript itself, and [defaultPhrases] only covers the lines spoken before
 * anything was heard (mic failures, silence).
 */
class AssistantEngine(
    context: Context,
    val transcriberName: String,
    private val capture: AudioCapture,
    private val transcriber: Transcriber,
    private val synthesizer: Synthesizer,
    vad: VoiceActivityDetector,
    private val conversation: Conversation,
    private val defaultPhrases: Phrases = Phrases.english,
    private val voiceGate: dev.lacia.app.voice.VoiceGate? = null,
) {

    private val appContext = context.applicationContext
    private val segmenter = VadSegmenter(vad)

    /**
     * One voice at a time. The microphone is a single HAL device and the assistant speaks with
     * the same speaker it listens with: two turns running at once overlap their answers — a wake
     * hit that fired mid-turn used to open a second screen while the first turn was still
     * talking, and the user heard the reply twice. A turn that arrives while another holds the
     * lock is refused, not queued; whoever asked can simply ask again.
     */
    private val turnMutex = Mutex()

    /**
     * Debug: writes the exact audio the voice gate scores to files/turn.wav.
     *
     * Enabled by creating files/save-turn.txt. Without this, "it refuses my voice" can only be
     * guessed at: the enrollment recordings and the live turn are written by different code paths
     * and comparing them offline is the only way to tell which one is wrong.
     */
    private fun saveTurnAudio(blocks: List<ShortArray>) {
        val flag = java.io.File(appContext.filesDir, "save-turn.txt")
        if (!flag.exists()) return
        flag.delete()

        val pcm = blocks.toShortArray()
        val file = java.io.File(appContext.filesDir, "turn.wav")
        val dataSize = pcm.size * 2
        val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1)
        header.putShort(1)
        header.putInt(16_000)
        header.putInt(32_000)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray())
        header.putInt(dataSize)
        file.outputStream().use { output ->
            output.write(header.array())
            val samples = java.nio.ByteBuffer.allocate(dataSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            for (sample in pcm) samples.putShort(sample)
            output.write(samples.array())
        }
        android.util.Log.i("Lacia.Voice", "saved the turn audio: ${pcm.size} samples")
    }

    private fun List<ShortArray>.toShortArray(): ShortArray {
        val total = sumOf { it.size }
        val output = ShortArray(total)
        var offset = 0
        for (block in this) {
            block.copyInto(output, offset)
            offset += block.size
        }
        return output
    }

    private fun isProbableNoise(text: String): Boolean {
        val normalised = dev.lacia.skills.UtterancePattern.normalise(text)
        if (normalised in KEEP) return false
        return normalised.length <= 2 || normalised in NOISE
    }

    /**
     * The phrases this turn speaks with: a locked assistant-reply language (user's choice, set
     * in settings — deliberately not the app's screen language) wins; without a lock the
     * utterance decides, and before anything was heard the build default applies.
     */
    private fun phrasesFor(utterance: String?): Phrases {
        val lock = OnboardingStore(appContext).assistantLanguage
        if (lock != null) return Phrases.forTag(lock) ?: defaultPhrases
        return utterance?.let { Phrases.forText(it) } ?: defaultPhrases
    }

    /**
     * One conversational turn.
     *
     * [noSpeechTimeoutMs] turns the turn into a follow-up window: if nobody starts speaking within
     * that time, the flow ends with [PipelineEvent.FollowUpExpired] instead of waiting forever. The
     * first turn of a session passes null and waits as long as it takes.
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun listenOnce(noSpeechTimeoutMs: Long? = null): Flow<PipelineEvent> = channelFlow {
        if (!turnMutex.tryLock()) {
            android.util.Log.w("Lacia.Engine", "turn refused: another turn is active")
            send(PipelineEvent.Failed("the assistant is already in a conversation"))
            return@channelFlow
        }
        // The wake service holds the microphone between turns and is how a second capture fails;
        // it also cannot fire while the assistant is talking if it is not listening at all.
        WakeWordService.suspend(appContext)
        val trace = TurnTrace()
        trace.mark("wake")
        // Speech produced from here to the turn's end is a record line naming this turn, which
        // is what makes a spoken transcript joinable against the latency trace.
        SpeechLog.turnTag = "voice-${System.currentTimeMillis()}"
        send(PipelineEvent.HotwordDetected)

        // The wake phrase is answered before the request is even made: a user who wonders
        // "is it even listening?" hears the answer within a second instead of after their
        // whole sentence produced silence. Spoken with the session's own language choice,
        // before the microphone is opened — the synthesiser blocks until the utterance is
        // played, so the ack is finished before the first frame of request audio is captured.
        // Only the first turn of a session acks: a follow-up window is already inside a
        // conversation, and "Yes?" at each one would interrupt the answer being given to it.
        if (noSpeechTimeoutMs == null) {
            trace.mark("ack")
            speakAndTrace(phrasesFor(null).wakeAck(), trace)
        }

        val segment = try {
            segmenter.collect(capture.blocks(), capture.blockDurationMs, trace, noSpeechTimeoutMs)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // The caller stopped the turn. Reporting a cancelled turn as a microphone failure was
            // how "StandaloneCoroutine was cancelled" reached the screen.
            throw cancelled
        } catch (throwable: Throwable) {
            send(PipelineEvent.Failed(phrasesFor(null).noMicrophone(throwable.message.orEmpty()), throwable))
            return@channelFlow
        }

        if (segment == null) {
            if (noSpeechTimeoutMs != null) {
                send(PipelineEvent.FollowUpExpired)
            } else {
                send(PipelineEvent.Failed(phrasesFor(null).nothingHeard()))
            }
            return@channelFlow
        }

        // Cheap and permanently useful: when recognition comes back empty, the first question is
        // always "how much audio did we actually capture?".
        android.util.Log.d(
            "Lacia.Engine",
            "segment ${segment.speechEndMs - segment.speechStartMs}ms, ${segment.pcm.size} blocks",
        )

        var finalTranscript: String? = null
        transcriber.transcribe(segment.pcm.asFlow())
            // Real ASR will burn a core; keep it off whatever dispatcher the session started on.
            .flowOn(Dispatchers.Default)
            .collect { event ->
                when (event) {
                    is AsrEvent.Partial -> send(PipelineEvent.Partial(event.text))
                    is AsrEvent.Final -> {
                        finalTranscript = event.text
                        trace.mark("asr_final")
                        send(PipelineEvent.Utterance(event.text))
                    }

                    is AsrEvent.Error -> send(
                        PipelineEvent.Failed(event.reason, event.cause),
                    )
                }
            }

        val utterance = finalTranscript?.takeIf { it.isNotBlank() }

        // Room noise reaches the recogniser as a single common word: "The." in the log, five turns
        // in a row. Routing that spends a model call and speaks an answer to a fridge.
        val speechMs = segment.speechEndMs - segment.speechStartMs
        // Noise reaches the recogniser as something word-shaped in two ways: a blip too short to
        // be a request (the VAD opened on the sound, the recogniser barely answered), and a
        // rendering of a real noise word. The floor is kept under every confirmation length so
        // "好" and "yes" survive; anything at or below it is the room, not the user.
        if (utterance != null && (isProbableNoise(utterance) || speechMs < MIN_SPEECH_MS)) {
            android.util.Log.d("Lacia.Engine", "ignoring noise input: '$utterance', ${speechMs}ms")
            if (noSpeechTimeoutMs != null) {
                send(PipelineEvent.FollowUpExpired)
            } else {
                send(PipelineEvent.TurnFinished("ignored noise"))
            }
            return@channelFlow
        }

        if (utterance == null) {
            send(
                PipelineEvent.TurnFinished(
                    trace.flush(),
                    awaitingAnswer = conversation.awaitingConfirmation || conversation.awaitingAnswer,
                ),
            )
            return@channelFlow
        }

        // The reply language follows the request language, so a Mandarin question gets a
        // Mandarin answer even on an English phone.
        val phrases = phrasesFor(utterance)

        // Who is speaking, checked before what was said is acted on. The wake word accepts anybody;
        // this is the first point where refusing is both possible and useful, and a command is long
        // enough for a speaker model to mean something.
        var speaker: String? = null
        var phoneControlAllowed = true
        val gate = voiceGate
        if (gate != null) {
            // Debug capture happens whether or not a voiceprint exists, so the audio can be
            // examined while the gate is switched off.
            saveTurnAudio(segment.pcm)

            // Several voices can be enrolled, each with its own permissions; the utterance's
            // embedding is computed once and compared against every stored print.
            val started = System.currentTimeMillis()
            val matched = gate.match(segment.pcm.toShortArray())
            trace.mark("voice")
            if (matched != null) {
                speaker = matched.name
                phoneControlAllowed = gate.phoneControlAllowed(matched.name)
                android.util.Log.i(
                    "Lacia.Voice",
                    "voice match \u201C${matched.name}\u201D: score ${"%.3f".format(matched.score)}, " +
                        "threshold ${"%.3f".format(matched.print.threshold)}, " +
                        "${System.currentTimeMillis() - started} ms",
                )
            } else if (gate.isEnrolled()) {
                android.util.Log.i(
                    "Lacia.Voice",
                    "voice refused: no enrolled print matched, ${System.currentTimeMillis() - started} ms",
                )
                val refusal = phrases.voiceNotRecognised()
                send(PipelineEvent.Reply(refusal))
                speakAndTrace(refusal, trace)
                send(PipelineEvent.TurnFinished(trace.flush()))
                return@channelFlow
            }
        }

        // The ears open with the work and close before the turn reports back. The routed call —
        // a skill, possibly a minutes-long screen task — owns the microphone meanwhile: this
        // ambient job is what lets the user speak into it, and [captureLock] is what lets the
        // task's own ask checkpoints listen exclusively. The single mailbox and lock are
        // per-turn on purpose: a task's user lines are that task's business.
        val mailbox = UtteranceMailbox()
        val captureLock = Mutex()
        val ambient = launch {
            listenToTaskSideSpeech(mailbox, captureLock, gate)
        }

        val ctx = SkillContext(
            appContext = appContext,
            speak = { text -> speakAndTrace(text, trace) },
            trace = trace,
            phrases = phrases,
            askUser = { question -> hearAnswer(question, trace, captureLock) },
            utterances = mailbox,
            speaker = speaker,
            phoneControlAllowed = phoneControlAllowed,
            // The one capture a skill may request: speaker enrollment records the actual voice.
            // Same lock as hearAnswer, so it cannot collide with the ambient listener.
            recordUtterance = {
                kotlinx.coroutines.delay(250)
                captureLock.withLock {
                    segmenter.collect(capture.blocks(), capture.blockDurationMs, trace, QUESTION_WINDOW_MS)
                }?.pcm
            },
        )

        try {
            val outcome = try {
                conversation.say(utterance, ctx)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                Outcome.Failed("routing failed", throwable)
            }
            trace.mark("route")

            val reply = when (outcome) {
                is Outcome.Spoken -> outcome.text
                is Outcome.Silent -> null
                is Outcome.Confirm -> outcome.prompt
                is Outcome.Ask -> outcome.prompt
                is Outcome.Unhandled -> phrases.unhandled()
                is Outcome.Failed -> phrases.failed(outcome.reason)
            }

            if (reply != null) {
                send(PipelineEvent.Reply(reply))
                // A streamed answer was already read out sentence by sentence while the model was
                // still writing it; speaking the whole text again would read it twice.
                val alreadySpoken = outcome is Outcome.Spoken && outcome.spoken
                if (!alreadySpoken) speakAndTrace(reply, trace)
            }
        } finally {
            // Close the ears before the report: the session's next listen opens its own capture
            // the moment this flow returns, and this HAL allows one capture at a time. The join
            // waits out a transcription already in flight; the timeout keeps a slow model from
            // delaying the next turn by more than a couple of seconds.
            withTimeoutOrNull(2_000) { ambient.cancelAndJoin() }
            // The phone-control episode's record closes with the turn: the caller's spoken
            // terminal reply already happened above, still carrying the episode tag.
            SpeechLog.endEpisode()
        }

        send(PipelineEvent.TurnFinished(trace.flush()))
    }.onCompletion {
        // Runs on completion, cancellation AND failure: the wake word comes back exactly once.
        turnMutex.unlock()
        WakeWordService.resume(appContext)
    }

    /**
     * Debug mode: one turn that stops after transcription.
     *
     * No router, no skill, no language model, no speech output. The point is to see exactly what
     * the recogniser heard from the microphone, so a wrong answer can be attributed to
     * recognition rather than to routing or to the model.
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun listenTranscribeOnly(): Flow<PipelineEvent> = channelFlow {
        val trace = TurnTrace()
        trace.mark("wake")
        send(PipelineEvent.HotwordDetected)

        val segment = try {
            segmenter.collect(capture.blocks(), capture.blockDurationMs, trace)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            // The caller stopped the turn. Reporting a cancelled turn as a microphone failure was
            // how "StandaloneCoroutine was cancelled" reached the screen.
            throw cancelled
        } catch (throwable: Throwable) {
            send(PipelineEvent.Failed(phrasesFor(null).noMicrophone(throwable.message.orEmpty()), throwable))
            return@channelFlow
        }

        if (segment == null) {
            send(PipelineEvent.Failed(phrasesFor(null).nothingHeard()))
            return@channelFlow
        }

        transcriber.transcribe(segment.pcm.asFlow())
            .flowOn(Dispatchers.Default)
            .collect { event ->
                when (event) {
                    is AsrEvent.Partial -> send(PipelineEvent.Partial(event.text))
                    is AsrEvent.Final -> {
                        trace.mark("asr_final")
                        send(PipelineEvent.Utterance(event.text))
                    }

                    is AsrEvent.Error -> send(PipelineEvent.Failed(event.reason, event.cause))
                }
            }

        send(PipelineEvent.TurnFinished(trace.flush()))
    }

    /**
     * Transcribes one utterance from the microphone without routing it.
     *
     * Used by [dev.lacia.app.voice.LaciaRecognitionService], which the system binds when another
     * app asks the assistant to recognise speech. Same microphone, same endpointer, same model as
     * a spoken turn; only the destination differs.
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    suspend fun transcribeMicrophone(): String? {
        val segment = segmenter.collect(capture.blocks(), capture.blockDurationMs) ?: return null
        var text: String? = null
        transcriber.transcribe(segment.pcm.asFlow())
            .flowOn(Dispatchers.Default)
            .collect { event ->
                if (event is AsrEvent.Final) text = event.text
            }
        return text
    }

    /**
     * Routes text through the same path a spoken turn takes, without the microphone. Used by the
     * debug screen to check the language model end to end.
     */
    suspend fun ask(text: String): Outcome {
        // Benchmark requests speak through the same record: without a turn tag their milestone
        // lines would be unattributable against a pulled speech artifact.
        SpeechLog.turnTag = "bench-${System.currentTimeMillis()}"
        val ctx = SkillContext(
            appContext = appContext,
            speak = { _ ->
                // A file-prompt run is a benchmark/debug turn: nobody is listening, the outcome
                // text is the deliverable, and the TTS engine can steal window focus mid-episode
                // (one "Google speech" dialog cost a turn). Silence is part of the contract here.
            },
            trace = null,
            phrases = Phrases.forText(text),
        )
        val outcome = conversation.say(text, ctx)
        // Same record boundary as the voice turn: benchmark speech is attributed per request.
        SpeechLog.endEpisode()
        return outcome
    }

    /**
     * Loads the speech model ahead of the first turn. Call from a coroutine, not the main thread.
     */
    suspend fun warmUp() = transcriber.warmUp()

    /**
     * Clears pending confirmation/question state. The benchmark's episode goals come through
     * here, and a goal must never be eaten by the ask of an episode that died mid-question.
     */
    fun resetPendingState() {
        conversation.resetPending()
    }

    /** True while the last outcome was a confirmation the app still waits for. */
    val awaitingConfirmation: Boolean
        get() = conversation.awaitingConfirmation

    /**
     * Transcribes PCM without touching the microphone. Used by the debug screen to prove the
     * recognition path on a pushed audio file.
     */
    fun transcribePcm(pcm: Flow<ShortArray>): Flow<dev.lacia.core.asr.AsrEvent> =
        transcriber.transcribe(pcm)

    /**
     * The ears that stay open while a task is in flight.
     *
     * A long task speaks and works for minutes, and a request that arrives mid-flight — "book
     * this one", "make it below 300" — has no turn of its own: the session's microphone is
     * owned by the task. This loop holds that same microphone between the task's own listening
     * windows (the ask checkpoints), cuts one segment at a time, transcribes it, filters noise
     * and, when a voiceprint is enrolled, refuses what the enrolled voice did not say. Whatever
     * survives lands in the mailbox, and the task reads it at its next step boundary.
     *
     * This phone opens one capture at a time — the wake service already hands its microphone
     * over for every command — so everything runs under [captureLock]: the ask checkpoint takes
     * it for its own window, and this loop holds it only for one short window at a time, so an
     * ask never waits much longer than the window is wide. While the assistant is speaking the
     * loop goes deaf: the hardware echo canceller softens the phone's own voice reaching the
     * mic, and what it cannot remove is dropped with the post-segment check below.
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private suspend fun listenToTaskSideSpeech(
        mailbox: UtteranceMailbox,
        captureLock: Mutex,
        gate: dev.lacia.app.voice.VoiceGate?,
    ) {
        while (currentCoroutineContext().isActive) {
            while (speaking.get()) {
                kotlinx.coroutines.delay(150)
            }
            val segment = captureLock.withLock {
                segmenter.collect(capture.blocks(), capture.blockDurationMs, null, AMBIENT_WINDOW_MS)
            } ?: continue

            // A segment cut while the phone was talking is the phone's own voice, not the
            // user's: the tail of the reply bled into the mic before the flag could stop the
            // next collection. Dropped rather than transcribed into a fake instruction.
            if (speaking.get()) continue

            var heard: String? = null
            transcriber.transcribe(segment.pcm.asFlow())
                .flowOn(Dispatchers.Default)
                .collect { event ->
                    if (event is AsrEvent.Final) heard = event.text
                }
            val line = heard?.takeIf { it.isNotBlank() && !isProbableNoise(it) } ?: continue

            val matched = gate?.match(segment.pcm.toShortArray())
            if (gate?.isEnrolled() == true && matched == null) {
                android.util.Log.i("Lacia.Ambient", "mid-task line refused by the voice gate")
                continue
            }
            android.util.Log.i("Lacia.Ambient", "mid-task: \"$line\"")
            mailbox.put(line)
        }
    }

    /**
     * One question asked aloud, one utterance heard back.
     *
     * Spoken mid-task by a skill working through [SkillContext.askUser]: the booking flow that
     * needs to know which room, the navigation that needs to know which of two restaurants. The
     * question is spoken with the turn's speaker, then one segment is cut from the microphone
     * and transcribed — the same shape as a follow-up turn, scoped to a single question. The
     * capture is taken under [captureLock], which is why an ask waits out the ambient loop's
     * current window before the mic becomes its exclusive listener.
     *
     * Returns null when nobody speaks within the answer window, when what was heard is room
     * noise, or when recognition failed. The caller decides what a silent user means.
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private suspend fun hearAnswer(
        question: String,
        trace: TurnTrace,
        captureLock: Mutex,
    ): String? {
        trace.mark("ask")
        speakAndTrace(question, trace)
        // A little room-echo decay after playback before the mic opens for the answer.
        kotlinx.coroutines.delay(250)
        val segment = captureLock.withLock {
            segmenter.collect(capture.blocks(), capture.blockDurationMs, trace, QUESTION_WINDOW_MS)
        } ?: return null
        var answer: String? = null
        transcriber.transcribe(segment.pcm.asFlow())
            .flowOn(Dispatchers.Default)
            .collect { event ->
                if (event is AsrEvent.Final) {
                    answer = event.text
                        .takeIf { it.isNotBlank() && !isProbableNoise(it) }
                }
            }
        trace.mark("answer")
        return answer
    }

    private suspend fun speakAndTrace(text: String, trace: TurnTrace) {        // Marks the handoff to TTS, not the first audible sample. Observing the true first
        // sample needs an AudioTrack hook; this is close enough to find regressions.
        trace.mark("tts_start")
        // The ambient listener's deaf periods are keyed off this flag rather than off a
        // subscription to the synthesiser: every speech path in the turn (acked lines, task
        // milestones, streamed replies, questions) funnels through here.
        speaking.set(true)
        try {
            synthesizer.speak(text)
        } finally {
            speaking.set(false)
        }
    }

    private companion object {
        /** Single words that a real request can plausibly be. */
        val KEEP = setOf("no", "yes", "ok", "okay", "stop", "cancel", "不", "是", "好", "对")

        /** What a noise burst decodes to on this recogniser. */
        val NOISE = setOf(
            "the", "a", "an", "and", "but", "oh", "uh", "um", "hmm", "er", "huh",
            "嗯", "呃", "哦", "噢", "喔", "哎", "嗯嗯", "呃呃",
        )

        /** Shorter than this, a transcript is the room: see the noise check in [listenOnce]. */
        const val MIN_SPEECH_MS = 350L

        /**
         * How long a question may wait for its answer. Matches the session's answer window: a
         * user who was just asked something is thinking, not ignoring the phone.
         */
        const val QUESTION_WINDOW_MS = 20_000L

        /**
         * How long the ambient listener waits out a silence before giving the capture up to the
         * next claimant (a question waiting for the mic). Only applies before speech starts; a
         * segment under way continues to its endpoint.
         */
        const val AMBIENT_WINDOW_MS = 2_500L
    }

    /**
     * True while the assistant's own voice is on its way through the speaker. The ambient
     * listener polls this to go deaf at the right moments; instance-level because one engine
     * serves every session, and exactly one turn's voice plays at a time.
     */
    private val speaking = java.util.concurrent.atomic.AtomicBoolean(false)
}
