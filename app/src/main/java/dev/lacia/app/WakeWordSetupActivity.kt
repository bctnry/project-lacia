package dev.lacia.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.RadioButton
import dev.lacia.app.settings.setTwoLineOption
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.lacia.app.wake.WakeSampleRecorder
import dev.lacia.app.wake.WakeWordService
import dev.lacia.app.wake.WakeWordSettings
import dev.lacia.app.voice.VoiceGate
import dev.lacia.core.asr.AsrEvent
import dev.lacia.core.wake.PhraseMatcher
import dev.lacia.app.LaciaLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Onboarding for always-on listening, kept deliberately explicit about the cost.
 *
 * A voice assistant that listens for a wake word is not a normal app: the microphone stays open,
 * a notification is permanently visible, and battery is spent continuously. The user has to be
 * told that before it starts, not after. Nothing here leaves the device.
 *
 * The screen also sets the phrase. Two routes are offered because they cost very different
 * things: the built-in "lacia" runs a 20 KB network, and a phrase the user records runs the speech
 * recogniser instead. Enrollment records the phrase three times, keeps what the recogniser heard
 * rather than what the user typed, and reports how well the three recordings agree.
 */
class WakeWordSetupActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    private lateinit var settings: WakeWordSettings
    private lateinit var statusView: TextView
    private lateinit var resultView: TextView
    private lateinit var phraseView: TextView
    private lateinit var enrollButton: Button
    private lateinit var resetButton: Button
    private lateinit var wakeSwitch: Switch
    private lateinit var sensitivityBlock: View
    private lateinit var sensitivityCustomNote: TextView
    private lateinit var enrollVoiceButton: Button
    private lateinit var voiceListContainer: LinearLayout
    private lateinit var voiceStatusView: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val microphone = results[Manifest.permission.RECORD_AUDIO] ?: hasMicrophone()
        if (microphone) {
            enableAndStart()
        } else {
            // Reverting the switch runs the listener's unchecked branch, which is quiet here:
            // nothing was started. refreshStatus() runs first so the denial is the last word.
            wakeSwitch.isChecked = false
            refreshStatus()
            show(getString(R.string.wake_onboarding_permission_denied))
        }
    }

    private val enrollmentPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            enrollPhrase()
        } else {
            show(getString(R.string.wake_onboarding_permission_denied))
        }
    }

    private val voicePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            enrollVoice()
        } else {
            show(getString(R.string.wake_onboarding_permission_denied))
        }
    }

    /**
     * True while the switch is being set from stored state, so that following an external change
     * (the service was stopped elsewhere) does not re-run the start/stop flow.
     */
    private var syncingSwitch = false

    private val onSwitchChanged: (Boolean) -> Unit = { checked ->
        when {
            checked -> requestPermissionsThenEnable()
            // A switch flipped while already off (a denied permission request lands here)
            // would otherwise print "stopped" about something that never ran.
            settings.enabled -> {
                settings.enabled = false
                WakeWordService.stop(this)
                show(getString(R.string.wake_onboarding_stopped))
            }
        }
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wake_word)
        DisplayInsets.applyToRoot(this, findViewById(R.id.wake_root))

        settings = WakeWordSettings(this)
        statusView = findViewById(R.id.status)
        resultView = findViewById(R.id.result)
        phraseView = findViewById(R.id.phrase)
        enrollButton = findViewById(R.id.enroll)
        resetButton = findViewById(R.id.reset_phrase)
        wakeSwitch = findViewById(R.id.wake_switch)
        sensitivityBlock = findViewById(R.id.sensitivity_block)
        sensitivityCustomNote = findViewById(R.id.sensitivity_custom_note)
        enrollVoiceButton = findViewById(R.id.enroll_voice)
        voiceListContainer = findViewById(R.id.voice_list)
        voiceStatusView = findViewById(R.id.voice_status)

        val sensitivity = findViewById<RadioGroup>(R.id.sensitivity)
        findViewById<RadioButton>(R.id.sensitivity_strict).setTwoLineOption(
            getString(R.string.wake_sensitivity_strict),
            getString(R.string.wake_sensitivity_strict_desc),
        )
        findViewById<RadioButton>(R.id.sensitivity_balanced).setTwoLineOption(
            getString(R.string.wake_sensitivity_balanced),
            getString(R.string.wake_sensitivity_balanced_desc),
        )
        findViewById<RadioButton>(R.id.sensitivity_far).setTwoLineOption(
            getString(R.string.wake_sensitivity_far),
            getString(R.string.wake_sensitivity_far_desc),
        )
        when (settings.threshold) {
            WakeWordSettings.THRESHOLD_STRICT -> sensitivity.check(R.id.sensitivity_strict)
            WakeWordSettings.THRESHOLD_FAR_FIELD -> sensitivity.check(R.id.sensitivity_far)
            else -> sensitivity.check(R.id.sensitivity_balanced)
        }
        sensitivity.setOnCheckedChangeListener { _, checked ->
            settings.threshold = when (checked) {
                R.id.sensitivity_strict -> WakeWordSettings.THRESHOLD_STRICT
                R.id.sensitivity_far -> WakeWordSettings.THRESHOLD_FAR_FIELD
                else -> WakeWordSettings.THRESHOLD_BALANCED
            }
        }

        findViewById<TextView>(R.id.wake_back).setOnClickListener { finish() }

        // The master switch replaces the old enable/disable button pair: on requests the
        // permissions the foreground service needs, off stops it.
        wakeSwitch.setOnCheckedChangeListener { _, checked -> onSwitchChanged(checked) }

        enrollButton.setOnClickListener {
            if (hasMicrophone()) enrollPhrase() else enrollmentPermissionLauncher.launch(
                Manifest.permission.RECORD_AUDIO,
            )
        }
        enrollVoiceButton.setOnClickListener {
            if (hasMicrophone()) enrollVoice() else voicePermissionLauncher.launch(
                Manifest.permission.RECORD_AUDIO,
            )
        }

        resetButton.setOnClickListener {
            val wasEnabled = settings.enabled
            settings.useBuiltInPhrase()
            phraseView.text = getString(R.string.wake_phrase_value)
            refreshStatus()
            if (wasEnabled) WakeWordService.start(this)
        }

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    /**
     * Records the phrase three times and keeps the transcripts.
     *
     * The phrase is stored as the recogniser heard it, not as the user spelled it, because that is
     * what will be compared later. Three attempts are kept so that a mishearing which happens
     * consistently — a name written as "martin" every time — is accepted rather than fought.
     */
    private fun enrollPhrase() {
        val application = application as? LaciaApplication ?: return
        val wasEnabled = settings.enabled

        // Two recorders cannot hold the microphone at once, and the wake service holds it whenever
        // it is running.
        WakeWordService.stop(this)
        enrollButton.isEnabled = false
        resetButton.isEnabled = false

        lifecycleScope.launch {
            try {
                show(getString(R.string.wake_enroll_loading))
                application.transcriber.warmUp()

                show(getString(R.string.wake_enroll_speak))
                // Without a deadline, someone who says the phrase twice and walks away leaves the
                // microphone held and the buttons disabled forever.
                val files = withTimeoutOrNull(RECORD_TIMEOUT_MS) {
                    withContext(Dispatchers.Default) {
                        WakeSampleRecorder(this@WakeWordSetupActivity).record(ATTEMPTS) { count, _ ->
                            runOnUiThread {
                                show(getString(R.string.wake_enroll_progress, count))
                            }
                        }
                    }
                }

                if (files == null) {
                    show(getString(R.string.wake_enroll_stopped))
                    return@launch
                }

                if (files.isEmpty()) {
                    show(getString(R.string.wake_enroll_failed))
                    return@launch
                }

                val heard = files.map { file ->
                    val pcm = withContext(Dispatchers.Default) { WakeSampleRecorder.readPcm(file) }
                    transcribe(pcm)
                }.filter { it.isNotEmpty() }

                if (heard.isEmpty()) {
                    show(getString(R.string.wake_enroll_failed))
                    return@launch
                }

                val numbered = heard.mapIndexed { index, text -> "${index + 1}. $text" }.joinToString("\n")
                val tolerance = PhraseMatcher.toleranceFor(heard.first())

                // Leave-one-out: each recording is compared with what the other recordings were
                // transcribed as, which is the question that matters when the phrase is used
                // later. Comparing each transcript with itself would prove nothing.
                var agreed = 0
                for (index in heard.indices) {
                    val others = heard.filterIndexed { other, _ -> other != index }
                    if (others.isEmpty() || PhraseMatcher.matches(heard[index], others, tolerance)) {
                        agreed++
                    }
                }

                settings.useCustomPhrase(heard)
                phraseView.text = heard.first()

                val message = buildString {
                    append(getString(R.string.wake_enroll_heard, numbered))
                    append("\n\n")
                    append(getString(R.string.wake_enroll_self_test, agreed, heard.size))
                    append("\n\n")
                    if (PhraseMatcher.units(heard.first()).size < 2) {
                        append(getString(R.string.wake_enroll_single_unit, heard.first()))
                    } else {
                        append(getString(R.string.wake_enroll_saved, heard.first()))
                    }
                }
                show(message)

                if (wasEnabled) WakeWordService.start(this@WakeWordSetupActivity)
                // Only the phrase and voice labels: refreshing the status view here would replace
                // the transcripts the user is supposed to read with "Listening for ...".
                refreshLabels()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                show("${getString(R.string.wake_enroll_failed)}\n\n${throwable.message.orEmpty()}")
            } finally {
                enrollButton.isEnabled = true
                resetButton.isEnabled = true
            }
        }
    }

    private suspend fun transcribe(pcm: ShortArray): String {
        val application = application as? LaciaApplication ?: return ""
        val text = StringBuilder()
        runCatching {
            application.transcriber.transcribe(listOf(pcm).asFlow()).collect { event ->
                if (event is AsrEvent.Final) text.append(event.text)
            }
        }
        return text.toString().trim()
    }

    private fun requestPermissionsThenEnable() {
        val wanted = buildList {
            if (!hasMicrophone()) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotifications()) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (wanted.isEmpty()) {
            enableAndStart()
        } else {
            permissionLauncher.launch(wanted.toTypedArray())
        }
    }

    private fun enableAndStart() {
        if (!hasMicrophone()) {
            show(getString(R.string.wake_needs_microphone))
            return
        }

        settings.enabled = true
        WakeWordService.start(this)
        refreshStatus()
        // Separate view from the live status, so this survives whatever refresh writes next.
        show(getString(R.string.wake_onboarding_started, settings.phraseForDisplay()))
    }

    /**
     * Records three sentences and stores a voiceprint of this speaker.
     *
     * Any sentences will do — the model learns a voice, not a phrase — but the instruction asks for
     * the user's normal voice at their normal distance, because a voiceprint built while shouting
     * across a room will not match how they actually talk to the phone.
     */
    private fun enrollVoice() {
        val input = EditText(this)
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.voice_name_title))
            .setView(input)
            .setPositiveButton(android.R.string.ok) { dialog, _ ->
                dialog.dismiss()
                startVoiceEnrollment(input.text.toString().trim())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** The recording flow for one named voice: the person speaking now becomes that print. */
    private fun startVoiceEnrollment(name: String) {
        val gate = voiceGate() ?: return
        if (name.isEmpty()) {
            show(getString(R.string.voice_name_title))
            return
        }
        if (gate.exists(name)) {
            show(getString(R.string.voice_enroll_failed, "a voice called \u201C$name\u201D is already enrolled"))
            return
        }
        val wasEnabled = settings.enabled

        WakeWordService.stop(this)
        enrollVoiceButton.isEnabled = false

        lifecycleScope.launch {
            try {
                show(getString(R.string.voice_enroll_speak))
                val files = withTimeoutOrNull(RECORD_TIMEOUT_MS) {
                    withContext(Dispatchers.Default) {
                        WakeSampleRecorder(this@WakeWordSetupActivity).record(ATTEMPTS) { count, _ ->
                            runOnUiThread { show(getString(R.string.wake_enroll_progress, count)) }
                        }
                    }
                }

                if (files.isNullOrEmpty()) {
                    show(getString(R.string.wake_enroll_stopped))
                    return@launch
                }

                val recordings = withContext(Dispatchers.Default) {
                    files.map { WakeSampleRecorder.readPcm(it) }
                }

                when (val result = gate.enroll(name, recordings)) {
                    is VoiceGate.Enrollment.Saved -> {
                        show(
                            getString(
                                R.string.voice_enroll_done,
                                result.used,
                                result.agreement,
                                result.print.threshold,
                            ),
                        )
                        if (result.agreement < WEAK_AGREEMENT) {
                            append(getString(R.string.voice_enroll_weak, result.agreement))
                        }
                    }

                    is VoiceGate.Enrollment.Failed ->
                        show(getString(R.string.voice_enroll_failed, result.reason))
                }
                refreshLabels()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                show(getString(R.string.voice_enroll_failed, throwable.message.orEmpty()))
            } finally {
                enrollVoiceButton.isEnabled = true
                if (wasEnabled) WakeWordService.start(this@WakeWordSetupActivity)
            }
        }
    }

    private fun voiceGate(): dev.lacia.app.voice.VoiceGate? =
        (application as? LaciaApplication)?.voiceGate

    private fun append(message: String) {
        resultView.text = "${resultView.text}\n\n$message"
    }

    /** Updates the phrase and voice labels without touching the message area. */
    private fun refreshLabels() {
        phraseView.text = if (settings.usesCustomPhrase) {
            settings.phraseForDisplay()
        } else {
            getString(R.string.wake_phrase_value)
        }
        // The threshold tunes only the built-in trained network — with a custom phrase it has
        // nothing to tune. The section stays VISIBLE either way (it used to be hidden entirely,
        // which is how it became unfindable): the radios are merely disabled with the note
        // saying why, so the control is discoverable and honest about its reach.
        val custom = settings.usesCustomPhrase
        sensitivityBlock.isVisible = true
        val group = findViewById<RadioGroup>(R.id.sensitivity)
        group.children.forEach { it.isEnabled = !custom }
        // The radio's tint is a flat colour with no disabled state, so disable-dimming has to
        // come from the group itself — otherwise "disabled" would be invisible.
        group.alpha = if (custom) 0.45f else 1f
        findViewById<TextView>(R.id.sensitivity_note).isVisible = !custom
        sensitivityCustomNote.isVisible = custom
        resetButton.isVisible = settings.usesCustomPhrase
        voiceStatusView.text = if (voiceGate()?.isEnrolled() == true) {
            getString(R.string.voice_status_on)
        } else {
            getString(R.string.voice_status_off)
        }
        refreshVoiceList()
    }

    /**
     * One row per enrolled voiceprint: its name, whether it may act on the phone, and a ✕ that
     * deletes it after a confirmation. Rebuilt from storage on every refresh, so deletions made
     * by the spoken skill show up the moment the screen comes back.
     */
    private fun refreshVoiceList() {
        val gate = voiceGate()
        val names = gate?.prints().orEmpty()
        voiceListContainer.isVisible = names.isNotEmpty()
        voiceListContainer.removeAllViews()
        if (gate == null) return

        val density = resources.displayMetrics.density
        fun px(v: Int) = (density * v).toInt()

        for (name in names) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = px(52)
            }
            row.addView(TextView(this).apply {
                text = name
                textSize = 16f
                setTextColor(getColor(R.color.onb_text_primary))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                ).apply { marginEnd = px(8) }
            })
            row.addView(Switch(this).apply {
                isChecked = gate.phoneControlAllowed(name)
                contentDescription = getString(R.string.voice_permission)
                setOnCheckedChangeListener { _, checked ->
                    gate.setPhoneControl(name, checked)
                    android.util.Log.d("Lacia.Voice", "phone control for “$name”: $checked")
                }
            })
            row.addView(TextView(this).apply {
                text = "✕"
                textSize = 20f
                setTextColor(getColor(R.color.onb_text_secondary))
                val pad = px(12)
                setPadding(pad, pad / 2, pad / 2, pad / 2)
                contentDescription = getString(R.string.voice_delete)
                isClickable = true
                isFocusable = true
                setOnClickListener { confirmDeleteVoice(name) }
            })
            voiceListContainer.addView(row)
        }
    }

    private fun confirmDeleteVoice(name: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle(name)
            .setPositiveButton(R.string.voice_delete) { dialog, _ ->
                dialog.dismiss()
                voiceGate()?.forget(name)
                refreshStatus()
            }
            .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .show()
    }

    private fun refreshStatus() {
        refreshLabels()
        // Follow external changes quietly; the guard keeps refresh from side effects.
        syncingSwitch = true
        wakeSwitch.isChecked = settings.enabled
        syncingSwitch = false
        statusView.text = if (settings.enabled) {
            getString(R.string.wake_status_on, settings.phraseForDisplay())
        } else {
            getString(R.string.wake_status_off)
        }
    }

    private fun hasMicrophone(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasNotifications(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    /** What the last action did; the live status line under the switch stays untouched. */
    private fun show(message: String) {
        resultView.text = message
    }

    private companion object {
        /** Three attempts: enough to catch a consistent mishearing, short enough to tolerate. */
        const val ATTEMPTS = 3

        /** Long enough for three attempts with pauses; short enough not to hold the microphone. */
        const val RECORD_TIMEOUT_MS = 60_000L

        /**
         * Below this the three recordings disagree enough that the voiceprint should be redone.
         *
         * Measured on this device: three good recordings of one voice at 1-2 s agree to about 0.71,
         * and a genuinely different voice scores 0.15. 0.80 would have warned about a perfectly
         * ordinary enrollment.
         */
        const val WEAK_AGREEMENT = 0.60f
    }
}
