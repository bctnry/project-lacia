package dev.lacia.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.lacia.app.onboarding.OnboardingActivity
import dev.lacia.app.voice.AssistSetup
import dev.lacia.app.wake.WakeWordSettings
import dev.lacia.core.asr.AsrEvent
import dev.lacia.core.common.PipelineEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Temporary debug harness, not the product UI.
 *
 * This activity exists so the pipeline can be driven by hand, one turn at a time, while the real
 * entry points (default-assistant session, foreground service, wake word) are being proven. It
 * shows the transcript, the reply and the latency line for every turn, which is the only way to
 * tell a slow model from a slow session.
 *
 * It is expected to be deleted or demoted once the voice interaction session works end to end.
 * Nothing in the product should depend on this screen existing.
 */
class MainActivity : ComponentActivity() {

    private lateinit var status: TextView
    private lateinit var log: TextView
    private lateinit var scroll: ScrollView
    private lateinit var talkButton: Button
    private lateinit var transcribeOnlyBox: android.widget.CheckBox

    private var turnJob: Job? = null

    private val engine get() = (application as LaciaApplication).engine

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startTurn()
        } else {
            append("Microphone permission denied; nothing can be recorded.")
        }
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.status)
        log = findViewById(R.id.log)
        scroll = findViewById(R.id.scroll)
        talkButton = findViewById(R.id.talk)
        transcribeOnlyBox = findViewById(R.id.transcribe_only)
        transcribeOnlyBox.isChecked = debugPreferences.getBoolean(KEY_TRANSCRIBE_ONLY, false)
        transcribeOnlyBox.setOnCheckedChangeListener { _, checked ->
            debugPreferences.edit().putBoolean(KEY_TRANSCRIBE_ONLY, checked).apply()
        }

        talkButton.setOnClickListener { startTurnWithPermissionCheck() }
        findViewById<Button>(R.id.open_settings).setOnClickListener {
            startActivity(android.content.Intent(this, ConfigActivity::class.java))
        }
        findViewById<Button>(R.id.onboarding).setOnClickListener {
            startActivity(android.content.Intent(this, OnboardingActivity::class.java))
        }
        findViewById<Button>(R.id.clear).setOnClickListener {
            log.text = ""
        }
        findViewById<Button>(R.id.record_samples).setOnClickListener { recordWakeSamples() }
        findViewById<Button>(R.id.test_wake).setOnClickListener { testWakePhrase() }
        findViewById<Button>(R.id.phone_control).setOnClickListener {
            runCatching {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.onFailure { append("could not open accessibility settings: ${it.message}") }
        }

        refreshStatus()


        // Reached by tapping the notification after one of the wake word fires.
        if (intent?.getBooleanExtra(EXTRA_AUTO_LISTEN, false) == true) {
            startTurnWithPermissionCheck()
        }

        // Load the recogniser now rather than inside the first command: a 182 MB encoder costs
        // one to two seconds, and paying that on the first turn looks like a bug.
        lifecycleScope.launch {
            runCatching { engine.warmUp() }
                .onFailure { throwable ->
                    if (throwable !is kotlinx.coroutines.CancellationException) {
                        append("speech model warm-up failed: ${throwable.message}")
                    }
                }
                .onSuccess { append("speech model loaded") }
            // Debug ordering: the wake service is started first so that a pushed speak.txt is
            // heard by it, which is the only way to exercise wake-then-command without a mouth.
            startWakeServiceIfPresent()
            transcribeSampleIfPresent()
            speakFileIfPresent()

            // Debug: the accessibility service binds just after the process starts, so the screen
            // listing is logged a moment later rather than in onCreate.
            kotlinx.coroutines.delay(2_500)
            if (dev.lacia.app.accessibility.Phone.available) {
                android.util.Log.i(
                    "Lacia.Phone",
                    dev.lacia.app.accessibility.Phone.describeScreen().take(3_000),
                )
            }
            askFromFileIfPresent()

            // Debug: a prompt dropped while the app is already open is picked up without a
            // restart. Restarting clears the accessibility binding, so a phone-control test that
            // needs the binding cannot be started that way.
            lifecycleScope.launch {
                while (true) {
                    kotlinx.coroutines.delay(1_500)
                    askFromFileIfPresent()
                }
            }

            wakeProbeIfPresent()
            phraseProbeIfPresent()
            voiceProbeIfPresent()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_LISTEN, false)) {
            startTurnWithPermissionCheck()
        }
        if (intent.getBooleanExtra(EXTRA_RUN_PROMPT, false)) {
            lifecycleScope.launch { askFromFileIfPresent() }
        }
    }

    /**
     * Records ten utterances of the wake phrase for training.
     *
     * Debug affordance: the detector ships trained on synthetic voices, and the user's own voice
     * is the data that matters most. Listening is stopped first because two recorders cannot hold
     * the microphone at once.
     */
    private fun recordWakeSamples() {
        if (!hasMicPermission()) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            append("Grant the microphone, then press the button again.")
            return
        }

        dev.lacia.app.wake.WakeWordService.stop(this)
        append("Recording ten samples. Say the phrase, then pause after each one.")
        lifecycleScope.launch {
            runCatching {
                dev.lacia.app.wake.WakeSampleRecorder(this@MainActivity).record(10) { count, durationMs ->
                    runOnUiThread { append("sample $count, ${durationMs} ms") }
                }
            }.onSuccess { files ->
                append("Recorded ${files.size} samples in files/wake-samples.")
            }.onFailure { throwable ->
                if (throwable is kotlinx.coroutines.CancellationException) return@onFailure
                append("recording failed: ${throwable.message}")
            }
        }
    }

    /**
     * Records one utterance and scores it against the wake model, without starting the service.
     *
     * The number printed here is the same number `Lacia.Wake` logs while listening, so a phrase can
     * be tried and judged in one place instead of two.
     */
    private fun testWakePhrase() {
        if (!hasMicPermission()) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            append("Grant the microphone, then press the button again.")
            return
        }

        dev.lacia.app.wake.WakeWordService.stop(this)
        append("Say the wake phrase now.")
        lifecycleScope.launch {
            runCatching {
                dev.lacia.app.wake.WakeSampleRecorder(this@MainActivity).record(1) { _, durationMs ->
                    runOnUiThread { append("recorded ${durationMs} ms") }
                }.firstOrNull()
            }.onSuccess { file ->
                if (file == null) {
                    append("nothing recorded")
                    return@onSuccess
                }
                val pcm = readWavBlocks(file).toShortArray()
                val settings = dev.lacia.app.wake.WakeWordSettings(this@MainActivity)

                if (settings.usesCustomPhrase) {
                    val transcription = StringBuilder()
                    engine.transcribePcm(listOf(pcm).asFlow()).collect { event ->
                        if (event is AsrEvent.Final) transcription.append(event.text)
                    }
                    val heard = transcription.toString().trim()
                    val tolerance = settings.customTolerance
                    val distance = dev.lacia.core.wake.PhraseMatcher.closestDistance(
                        heard,
                        settings.customPhrases,
                    )
                    append(
                        "heard ‘%s’ — %s (distance %s, allowed %d)".format(
                            heard,
                            if (distance <= tolerance) "would wake" else "would not wake",
                            if (distance == dev.lacia.core.wake.PhraseMatcher.NO_MATCH) "none" else distance,
                            tolerance,
                        ),
                    )
                } else {
                    val threshold = settings.threshold
                    dev.lacia.core.wake.WakePhraseScorer(this@MainActivity).use { scorer ->
                        val score = scorer.score(pcm)
                        append(
                            "wake score %.3f — %s (threshold %.2f)".format(
                                score,
                                if (score >= threshold) "would wake" else "below threshold",
                                threshold,
                            ),
                        )
                    }
                }
            }.onFailure { throwable ->
                if (throwable is kotlinx.coroutines.CancellationException) return@onFailure
                append("wake test failed: ${throwable.message}")
            }
        }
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

    private fun startTurnWithPermissionCheck() {
        if (hasMicPermission()) {
            startTurn()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Debug: speaks the contents of files/speak.txt, for checking a long reply end to end. */
    private suspend fun speakFileIfPresent() {
        val file = java.io.File(filesDir, "speak.txt")
        if (!file.exists()) return
        val text = file.readText().trim()
        file.delete()
        if (text.isEmpty()) return
        runCatching { (application as LaciaApplication).synthesizer.speak(text) }
            .onFailure { append("speak failed: ${it.message}") }
    }

    /**
     * Debug probe: runs the trained wake-word detector over a WAV in the app's files directory.
     *
     * `wake.txt` may hold a threshold to try instead of the built-in one, so the operating point
     * can be tuned against a recording without rebuilding. The recogniser's transcript is printed
     * next to the score because the two disagreeing is exactly the problem the model exists to
     * fix.
     */
    private suspend fun wakeProbeIfPresent() {
        val wav = java.io.File(filesDir, "wake.wav")
        if (!wav.exists()) return

        val threshold = java.io.File(filesDir, "wake.txt")
            .takeIf { it.exists() }
            ?.readText()
            ?.trim()
            ?.toFloatOrNull()
            ?: dev.lacia.core.wake.TrainedHotwordDetector.DEFAULT_THRESHOLD

        val blocks = runCatching { readWavBlocks(wav) }.getOrElse { throwable ->
            android.util.Log.e(SAMPLE_TAG, "wake probe could not read the wav", throwable)
            return
        }

        val transcription = StringBuilder()
        engine.transcribePcm(blocks.asFlow()).collect { event ->
            if (event is AsrEvent.Final) transcription.append(event.text)
        }

        val detector = dev.lacia.core.wake.TrainedHotwordDetector(
            context = this,
            vad = dev.lacia.core.audio.AdaptiveVad(),
            threshold = threshold,
        )
        val hits = ArrayList<dev.lacia.core.wake.HotwordHit>()
        runCatching {
            detector.attach(blocks.asFlow()).collect { hits += it }
        }.onFailure { android.util.Log.e(SAMPLE_TAG, "wake probe failed", it) }
        detector.release()

        val scores = hits.joinToString { it.confidence.toString() }
        android.util.Log.i(
            SAMPLE_TAG,
            "wake probe: threshold=$threshold asr='$transcription' hits=${hits.size} scores=[$scores]",
        )
        append("wake probe: threshold $threshold / asr '$transcription' -> ${hits.size} hits")
        wav.delete()
        java.io.File(filesDir, "wake.txt").delete()
    }

    /**
     * Debug: starts the wake-word service when `files/start-wake.txt` is present.
     *
     * The service is not exported, so adb cannot start it, and the setup screen needs an unlocked
     * phone. This lets the always-on path be exercised — including which detector it picks for a
     * custom phrase — while the phone is locked.
     */
    private fun startWakeServiceIfPresent() {
        val file = java.io.File(filesDir, "start-wake.txt")
        if (!file.exists()) return
        file.delete()
        android.util.Log.i(SAMPLE_TAG, "starting the wake-word service on request")
        dev.lacia.app.wake.WakeWordService.start(this)
    }

    /**
     * Debug probe: enrolls a voiceprint from three wav files and scores two more against it.
     *
     * `voice-a.wav`, `voice-b.wav` and `voice-c.wav` are the enrollment; `verify.wav` is scored
     * against the result. The stored voiceprint is deleted afterwards, because a print built from
     * synthetic voices would refuse the person who owns the phone.
     */
    private suspend fun voiceProbeIfPresent() {
        val files = listOf("voice-a.wav", "voice-b.wav", "voice-c.wav")
            .map { java.io.File(filesDir, it) }
        if (files.any { !it.exists() }) return

        val gate = (application as LaciaApplication).voiceGate
        val started = System.currentTimeMillis()
        val recordings = files.map { readWavBlocks(it).toShortArray() }
        val result = runCatching { gate.enroll("probe", recordings) }.getOrElse { throwable ->
            android.util.Log.e(SAMPLE_TAG, "voice probe: enrollment failed", throwable)
            files.forEach { it.delete() }
            return
        }

        when (result) {
            is dev.lacia.app.voice.VoiceGate.Enrollment.Saved -> {
                android.util.Log.i(
                    SAMPLE_TAG,
                    "voice probe: enrolled \u201C${result.name}\u201D from ${result.used} clips in " +
                        "${System.currentTimeMillis() - started} ms, " +
                        "agreement %.3f, threshold %.3f".format(result.agreement, result.print.threshold),
                )
            }

            is dev.lacia.app.voice.VoiceGate.Enrollment.Failed -> {
                android.util.Log.e(SAMPLE_TAG, "voice probe: ${result.reason}")
                files.forEach { it.delete() }
                return
            }
        }

        val probe = java.io.File(filesDir, "verify.wav")
        if (probe.exists()) {
            val pcm = readWavBlocks(probe).toShortArray()
            val match = gate.match(pcm)
            android.util.Log.i(
                SAMPLE_TAG,
                "voice probe: matched ${match?.name ?: "none"}, " +
                    "score ${match?.score?.let { "%.3f".format(it) } ?: "unavailable"}, " +
                    "threshold ${match?.print?.threshold?.let { t -> "%.3f".format(t) } ?: "n/a"} -> " +
                    if (match != null) "accepted" else "refused",
            )
            probe.delete()
        }

        gate.prints().forEach { gate.forget(it) }
        files.forEach { it.delete() }
        append("voice probe done; stored voiceprints removed again")
    }

    /**
     * Debug probe: runs the phrase-gate detector over a WAV in the app's files directory.
     *
     * `phrase.txt` holds the enrolled variants, one per line. Without it the saved custom phrase
     * is used, and without that "hey marvin". This runs the same detector and the same recogniser
     * the service runs, so a custom phrase can be judged without speaking into the phone.
     */
    private suspend fun phraseProbeIfPresent() {
        val wav = java.io.File(filesDir, "phrase.wav")
        if (!wav.exists()) return

        val phrases = java.io.File(filesDir, "phrase.txt")
            .takeIf { it.exists() }
            ?.readLines()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?: dev.lacia.app.wake.WakeWordSettings(this).customPhrases.takeIf { it.isNotEmpty() }
            ?: listOf("hey marvin")

        val blocks = runCatching { readWavBlocks(wav) }.getOrElse { throwable ->
            android.util.Log.e(SAMPLE_TAG, "phrase probe could not read the wav", throwable)
            return
        }

        val detector = dev.lacia.core.wake.PhraseGateHotwordDetector(
            phrases = phrases,
            transcriber = (application as LaciaApplication).transcriber,
            vad = dev.lacia.core.audio.AdaptiveVad(),
        )
        val hits = ArrayList<dev.lacia.core.wake.HotwordHit>()
        runCatching {
            detector.attach(blocks.asFlow()).collect { hits += it }
        }.onFailure { android.util.Log.e(SAMPLE_TAG, "phrase probe failed", it) }
        detector.release()

        android.util.Log.i(
            SAMPLE_TAG,
            "phrase probe: ${phrases.joinToString(" | ")} tolerance=" +
                "${dev.lacia.core.wake.PhraseMatcher.toleranceFor(phrases.first())} hits=${hits.size}",
        )
        append("phrase probe: ${phrases.first()} -> ${hits.size} hits")
        wav.delete()
        java.io.File(filesDir, "phrase.txt").delete()
    }

    /**
     * Debug affordance, not a product feature.
     *
     * If `prompt.txt` is pushed into the app's files directory, route its contents through the
     * assistant and log the outcome, then delete the file. This is the only way to test the
     * language model path without speaking, and it exercises the same code a spoken turn uses.
     *
     *     adb push prompt.txt /data/local/tmp/
     *     adb shell run-as dev.lacia.app cp /data/local/tmp/prompt.txt files/prompt.txt
     */
    private suspend fun askFromFileIfPresent() {
        val file = java.io.File(filesDir, "prompt.txt")
        if (!file.exists()) return
        val prompt = runCatching { file.readText().trim() }.getOrNull().orEmpty()
        file.delete()
        if (prompt.isEmpty()) return

        append("asking: $prompt")
        val outcome = runCatching { engine.ask(prompt) }
            .getOrElse { throwable ->
                android.util.Log.e(SAMPLE_TAG, "llm path failed", throwable)
                append("llm path failed: ${throwable.message}")
                return
            }
        append("llm: $outcome")
        android.util.Log.i(SAMPLE_TAG, "llm outcome: $outcome")
    }

    /**
     * Debug affordance, not a product feature.
     *
     * If `sample.wav` (16 kHz mono PCM16) is pushed into the app's files directory, transcribe it
     * on launch and log the result. This is the only way to test recognition without speaking
     * into the microphone, which makes it worth its weight while the ASR path is being proven.
     *
     *     adb push sample.wav /data/local/tmp/
     *     adb shell run-as dev.lacia.app cp /data/local/tmp/sample.wav files/sample.wav
     */
    private suspend fun transcribeSampleIfPresent() {
        val file = java.io.File(filesDir, "sample.wav")
        android.util.Log.i(SAMPLE_TAG, "looking for ${file.absolutePath} (exists=${file.exists()})")
        if (!file.exists()) return

        val blocks = runCatching { readWavBlocks(file) }.getOrElse { throwable ->
            android.util.Log.e(SAMPLE_TAG, "could not read sample.wav", throwable)
            append("could not read sample.wav: ${throwable.message}")
            return
        }

        append("transcribing ${file.name} (${blocks.sumOf { it.size }} samples)")
        val text = StringBuilder()
        engine.transcribePcm(blocks.asFlow()).collect { event ->
            when (event) {
                is AsrEvent.Partial -> Unit
                is AsrEvent.Final -> text.append(event.text)
                is AsrEvent.Error -> {
                    android.util.Log.e(SAMPLE_TAG, "asr error: ${event.reason}", event.cause)
                    append("asr error: ${event.reason}")
                }
            }
        }
        append("transcript: $text")
        android.util.Log.i(SAMPLE_TAG, "transcript: $text")
    }

    /** Minimal RIFF walk: find the `data` chunk rather than assuming a 44-byte header. */
    private fun readWavBlocks(file: java.io.File): List<ShortArray> {
        val bytes = file.readBytes()
        var offset = 12
        var dataStart = -1
        var dataSize = 0

        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = (bytes[offset + 4].toInt() and 0xFF) or
                ((bytes[offset + 5].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 6].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 7].toInt() and 0xFF) shl 24)
            if (id == "data") {
                dataStart = offset + 8
                dataSize = size
                break
            }
            offset += 8 + size + (size % 2)
        }

        require(dataStart >= 0) { "no data chunk in ${file.name}" }
        val end = minOf(dataStart + dataSize, bytes.size)
        val samples = ShortArray((end - dataStart) / 2) { index ->
            val low = bytes[dataStart + index * 2].toInt() and 0xFF
            val high = bytes[dataStart + index * 2 + 1].toInt()
            ((high shl 8) or low).toShort()
        }
        return samples.toList().chunked(320).map { it.toShortArray() }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        turnJob?.cancel()
        super.onDestroy()
    }

    private fun refreshStatus() {
        val isAssistant = AssistSetup.isDefaultAssistant(this)
        val app = application as LaciaApplication
        val wake = WakeWordSettings(this)
        status.text = buildString {
            append("assistant: ").append(if (isAssistant) "yes" else "no")
            append("\n speech: ").append(app.speechStatus)
            append("  ·  mic: ").append(if (hasMicPermission()) "granted" else "not granted")
            append("\n llm: ").append(app.llm.status)
            append("\n wake: ").append(
                if (wake.enabled) "on — “${wake.phraseForDisplay()}”" else "off",
            )
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun startTurn() {
        turnJob?.cancel()
        talkButton.isEnabled = false
        status.text = getString(R.string.status_listening)
        append("--- turn ---")

        turnJob = lifecycleScope.launch {
            try {
                // The symmetrical first half of the handover in finally below: the wake service
                // gives the microphone up for the whole conversation, not for one turn, because
                // a session can outlast the wake service's own two-minute resume fallback and
                // this phone's HAL allows one capture at a time.
                if (dev.lacia.app.wake.WakeWordSettings(this@MainActivity).enabled) {
                    runCatching { dev.lacia.app.wake.WakeWordService.suspend(this@MainActivity) }
                }

                // The same continuation rule as the voice session: after a reply the microphone
                // stays open briefly, and after a question it stays open until answered. Without
                // this, answering "yes" required saying the wake word again.
                var turns = 0
                var asked = false
                while (true) {
                    var question = false
                    var completed = false
                    val window = when {
                        turns == 0 -> null
                        asked -> ANSWER_WINDOW_MS
                        else -> FOLLOW_UP_WINDOW_MS
                    }

                    val events = if (transcribeOnlyBox.isChecked) {
                        engine.listenTranscribeOnly()
                    } else {
                        engine.listenOnce(window)
                    }

                    events.collect { event ->
                        when (event) {
                            PipelineEvent.HotwordDetected -> status.text = getString(R.string.status_listening)

                            is PipelineEvent.Partial -> status.text = "… ${event.text}"

                            is PipelineEvent.Utterance -> append("heard: ${event.text}")

                            is PipelineEvent.Reply -> append("lacia: ${event.text}")

                            is PipelineEvent.Failed -> append("failed: ${event.reason}")

                            is PipelineEvent.TurnFinished -> {
                                append(event.summary)
                                question = event.awaitingAnswer
                                completed = true
                            }

                            PipelineEvent.FollowUpExpired -> {
                                append("no follow-up")
                                completed = false
                            }
                        }
                    }

                    turns++
                    if (!completed || turns >= MAX_TURNS) break
                    asked = question
                    append("--- follow-up ---")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                // A new turn cancels the previous one; that is normal control flow, not an error
                // to print in the log.
                throw cancelled
            } catch (throwable: Throwable) {
                append("error: ${throwable.message}")
            } finally {
                status.text = getString(R.string.status_idle)
                talkButton.isEnabled = true

                // The service gave the microphone up for this turn; give it back. Without this the
                // wake word stays deaf until the service's own timeout expires.
                if (dev.lacia.app.wake.WakeWordSettings(this@MainActivity).enabled) {
                    dev.lacia.app.wake.WakeWordService.resume(this@MainActivity)
                }
            }
        }
    }

    private fun append(line: String) {
        log.append(if (log.text.isEmpty()) line else "\n$line")
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private val debugPreferences by lazy {
        getSharedPreferences("lacia.debug", MODE_PRIVATE)
    }

    companion object {
        /** Set when a wake word fired; the activity opens and starts a turn immediately. */
        const val EXTRA_AUTO_LISTEN = "auto_listen"

        /** Debug: process files/prompt.txt again without restarting the process. */
        const val EXTRA_RUN_PROMPT = "run_prompt"

        private const val KEY_TRANSCRIBE_ONLY = "transcribeOnly"

        // Matches the home screen's window; both were reported too short in use.
        private const val FOLLOW_UP_WINDOW_MS = 10_000L
        private const val ANSWER_WINDOW_MS = 20_000L

        /** Matched with the session loop: a booking-length exchange spends a dozen turns. */
        private const val MAX_TURNS = 20

        private const val SAMPLE_TAG = "Lacia.Sample"
    }
}
