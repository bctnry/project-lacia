package dev.lacia.core.router.responsiveness

import dev.lacia.core.router.LlmClient
import dev.lacia.core.router.LlmDelta
import dev.lacia.core.router.LlmRequest
import dev.lacia.core.tts.Synthesizer
import dev.lacia.skills.AppNameMatcher
import dev.lacia.skills.PhoneController
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * The pieces a voice-responsiveness scenario needs: a simulated wall clock, a recording speaker,
 * a language model that answers from a script, and a phone whose screen changes on every action.
 *
 * The clock is simulated on purpose. Real episodes spend their time waiting for model calls and
 * screen settles; a suite that sleeps those minutes would be too slow to run often, and its
 * measurements would be noise. Here one model call costs [ScriptedLlm.thinkMs] and one action
 * costs [ScriptedPhone.actionMs], which is enough to compare cadence against a policy.
 */

/** Simulated wall clock in milliseconds. */
class SimulatedClock {
    private var now = 0L

    @Synchronized
    fun nowMs(): Long = now

    @Synchronized
    fun advance(ms: Long) {
        now += ms
    }
}

/** One spoken line and the moment it was said. */
data class SaidLine(val text: String, val atMs: Long)

/** Collects what the assistant said, with simulated timestamps. */
class SpeechRecorder(private val clock: SimulatedClock) {
    private val lines = ArrayList<SaidLine>()

    val speech: List<SaidLine>
        get() = synchronized(lines) { lines.toList() }

    val texts: List<String>
        get() = speech.map { it.text }

    suspend fun say(text: String) {
        synchronized(lines) { lines.add(SaidLine(text, clock.nowMs())) }
    }
}

/**
 * A model that answers with a fixed script, one reply per call. A model turn costs
 * [thinkMs] of simulated time; the fallback keeps a scenario terminating when it runs out of
 * script (an unproven "done" is accepted after two refusals).
 */
class ScriptedLlm(
    private val clock: SimulatedClock,
    replies: List<String>,
    private val thinkMs: Long = 12_000,
    private val fallback: String = """{"action":"done","reply":"Finished.","proof":"Step"}""",
) : LlmClient {

    private val queue = ArrayDeque(replies)

    var calls = 0
        private set

    override fun stream(request: LlmRequest): Flow<LlmDelta> = flow {
        calls++
        clock.advance(thinkMs)
        emit(LlmDelta.Text(if (queue.isEmpty()) fallback else queue.removeFirst()))
    }
}

/**
 * A phone with a scripted screen. Every successful action changes the listing (so the loop's
 * unchanged-screen budget never fires) and costs [actionMs] of simulated time; a failed tap
 * leaves the screen unchanged and is recorded as a failure.
 *
 * [afterAction] runs after a tap, which is how a scenario injects "stop" mid-task without a
 * microphone.
 */
class ScriptedPhone(
    private val clock: SimulatedClock,
    private val actionMs: Long = 4_000,
) : PhoneController {

    data class Action(val kind: String, val detail: String, val atMs: Long)

    var screen = "app=com.example.launcher\n[1] TextView \"Home\" center=(540,1200)"
        private set

    private val log = ArrayList<Action>()

    val actions: List<Action>
        get() = synchronized(log) { log.toList() }

    /** Results for successive taps; an empty queue means every tap succeeds. */
    val tapResults = ArrayDeque<Boolean>()

    /** Runs after a tap is recorded, for scenarios that push user speech into the task. */
    var afterAction: ((String) -> Unit)? = null

    /** The payload a primitive returns on the next "result:" line. */
    var lastActionPayload = ""
        private set

    private var screenVersion = 0

    private fun record(kind: String, detail: String = "") {
        clock.advance(actionMs)
        synchronized(log) { log.add(Action(kind, detail, clock.nowMs())) }
        screenVersion++
        screen = "app=com.example\n[$screenVersion] TextView \"Step $screenVersion\" center=(540,1200)"
        afterAction?.invoke(kind)
    }

    override val available: Boolean = true

    override fun describeScreen(): String = screen

    override suspend fun screenshotJpeg(maxWidth: Int, quality: Int): ByteArray? = null

    override fun installedApps(): List<AppNameMatcher.Candidate> = listOf(
        AppNameMatcher.Candidate("Chrome", "com.android.chrome"),
        AppNameMatcher.Candidate("Settings", "com.android.settings"),
    )

    override fun launch(packageName: String): Boolean {
        record("launch", packageName)
        return true
    }

    override suspend fun tap(x: Int, y: Int): Boolean {
        val ok = if (tapResults.isEmpty()) true else tapResults.removeFirst()
        clock.advance(actionMs)
        synchronized(log) { log.add(Action("tap", "$x,$y", clock.nowMs())) }
        afterAction?.invoke("tap")
        if (ok) {
            screenVersion++
            screen = "app=com.example\n[$screenVersion] TextView \"Step $screenVersion\" center=(540,1200)"
        }
        return ok
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        record("swipe")
        return true
    }

    override fun type(text: String): Boolean {
        record("type", text)
        return true
    }

    override suspend fun pressEnter(): Boolean {
        record("enter")
        return true
    }

    override fun back(): Boolean {
        record("back")
        return true
    }

    override fun home(): Boolean {
        record("home")
        return true
    }

    override fun openApp(nameOrPackage: String): Boolean {
        record("openApp", nameOrPackage)
        return true
    }

    override fun boundsOfLabel(label: String): IntArray? = null

    override suspend fun longPress(x: Int, y: Int): Boolean {
        record("longPress")
        return true
    }

    override suspend fun pickDate(month: Int, day: Int, label: String?): Boolean = false

    override suspend fun alarmSet(hour: Int, minute: Int, days: String, vibrate: Boolean, ringtone: String, date: String): Boolean = false

    override suspend fun zipScan(fileName: String, mode: String): Boolean = false

    override suspend fun fileRenameByDate(prefix: String, namingTemplate: String): Boolean = false

    override fun lastActionText(): String = lastActionPayload

    override suspend fun smsSend(to: String, text: String): Boolean {
        record("smsSend", to)
        lastActionPayload = "SMS sent to $to"
        return true
    }
}

/**
 * The innermost synthesizer for the suite: records the line, then charges [speechMs] of
 * simulated time. Wrapped in the production `RecordedSynthesizer` so the suite exercises the
 * same SpeechLog chokepoint the app uses.
 */
class ClockSynthesizer(
    private val clock: SimulatedClock,
    private val recorder: SpeechRecorder,
    private val speechMs: Long = 600,
) : Synthesizer {

    override suspend fun speak(text: String) {
        recorder.say(text)
        clock.advance(speechMs)
    }

    override fun stop() = Unit

    override fun release() = Unit
}
