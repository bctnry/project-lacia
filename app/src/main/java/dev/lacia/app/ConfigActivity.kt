package dev.lacia.app

import android.Manifest
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import dev.lacia.app.LaciaLocale
import dev.lacia.app.onboarding.OnboardingStore
import dev.lacia.app.peripheral.PeripheralManager
import dev.lacia.app.settings.StatusSummary
import dev.lacia.app.settings.setTwoLineOption
import dev.lacia.app.voice.AssistSetup
import dev.lacia.app.wake.WakeWordService
import dev.lacia.app.wake.WakeWordSettings

/**
 * Settings hub: the screen the debug screen could never be.
 *
 * The app's configuration lived in two long forms reachable only from the debug harness, and the
 * state of the assistant lived on yet another screen. This hub shows the state once, then routes
 * to one sub-screen per topic. It holds the only toggle that runs without opening a sub-screen:
 * the wake-word master switch, since turning listening on and off is the one change people will
 * want without reading anything.
 *
 * Everything stateful is rebuilt in [onResume]: a sub-screen can change the very value shown
 * here, and the system can grant the assistant role while this screen sits underneath the
 * system picker.
 */
class ConfigActivity : ComponentActivity() {

    private lateinit var statusView: TextView
    private lateinit var noticeView: TextView
    private lateinit var wakeSwitch: Switch
    private lateinit var wakeSummary: TextView
    private lateinit var llmSummary: TextView
    private lateinit var assistantSummary: TextView
    private lateinit var assistantHint: TextView
    private lateinit var languageSummary: TextView
    private lateinit var personaSummary: TextView
    private lateinit var devicesSummary: TextView
    private lateinit var versionSummary: TextView

    /**
     * True while the switch is being set from stored state. [onResume] follows changes made in a
     * sub-screen or by the system, and without this guard "following" a change would re-run the
     * whole start/stop flow a second time with a stale notice to show for it.
     */
    private var syncingWakeSwitch = false

    private val permissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        if (results[Manifest.permission.RECORD_AUDIO] == true) {
            enableAndStart()
        } else {
            // Reverting the switch quietly, then stating why.
            syncingWakeSwitch = true
            wakeSwitch.isChecked = false
            syncingWakeSwitch = false
            notice(getString(R.string.config_wake_needs_mic))
        }
        updateViews()
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_config)
        DisplayInsets.applyToRoot(this, findViewById(R.id.config_root))

        statusView = findViewById(R.id.config_status)
        noticeView = findViewById(R.id.config_notice)
        wakeSwitch = findViewById(R.id.config_wake_switch)
        wakeSummary = findViewById(R.id.config_wake_summary)
        llmSummary = findViewById(R.id.config_llm_summary)
        assistantSummary = findViewById(R.id.config_assistant_summary)
        assistantHint = findViewById(R.id.config_assistant_hint)
        languageSummary = findViewById(R.id.config_language_summary)
        personaSummary = findViewById(R.id.config_persona_summary)
        devicesSummary = findViewById(R.id.config_devices_summary)
        versionSummary = findViewById(R.id.config_version_summary)

        findViewById<View>(R.id.config_back).setOnClickListener { finish() }
        findViewById<View>(R.id.config_wake_row).setOnClickListener {
            startActivity(Intent(this, WakeWordSetupActivity::class.java))
        }
        findViewById<View>(R.id.config_llm_row).setOnClickListener {
            startActivity(Intent(this, ProviderSettingsActivity::class.java))
        }
        findViewById<View>(R.id.config_persona_row).setOnClickListener {
            startActivity(Intent(this, PersonaSettingsActivity::class.java))
        }
        findViewById<View>(R.id.config_language_row).setOnClickListener {
            startActivity(Intent(this, LanguageSettingsActivity::class.java))
        }
        findViewById<View>(R.id.config_devices_row).setOnClickListener {
            startActivity(Intent(this, DevicesActivity::class.java))
        }
        findViewById<View>(R.id.config_diagnostics_row).setOnClickListener {
            shareDiagnostics()
        }
        findViewById<View>(R.id.config_about_row).setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }
        findViewById<View>(R.id.config_assistant_row).setOnClickListener {
            AssistSetup.openAssistantSettings(this)
        }

        versionSummary.text = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        }.getOrDefault("").ifEmpty { "?" }

        wakeSwitch.setOnCheckedChangeListener { _, checked -> onWakeChecked(checked) }

        bindCadenceRadios()

        updateViews()
    }

    override fun onResume() {
        super.onResume()
        // Follow changes made in a sub-screen or by the system, quietly.
        syncingWakeSwitch = true
        wakeSwitch.isChecked = WakeWordSettings(this).enabled
        syncingWakeSwitch = false
        updateViews()
    }

    /** The one action this screen performs directly: master-switching the wake service. */
    private fun onWakeChecked(checked: Boolean) {
        if (syncingWakeSwitch) return
        if (checked) {
            val wanted = buildList {
                if (!granted(Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !granted(Manifest.permission.POST_NOTIFICATIONS)
                ) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            if (wanted.isEmpty()) {
                enableAndStart()
            } else {
                permissions.launch(wanted.toTypedArray())
            }
        } else {
            val settings = WakeWordSettings(this)
            if (settings.enabled) {
                settings.enabled = false
                WakeWordService.stop(this)
                notice(getString(R.string.config_wake_stopped))
            }
        }
        updateViews()
    }

    private fun enableAndStart() {
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            wakeSwitch.isChecked = false
            notice(getString(R.string.config_wake_needs_mic))
            return
        }
        val settings = WakeWordSettings(this)
        settings.enabled = true
        WakeWordService.start(this)
        notice(getString(R.string.config_wake_started, settings.phraseForDisplay()))
        updateViews()
    }

    /** Transient result of the last action here; the state block above stays pure state. */
    private fun notice(message: String) {
        noticeView.text = message
        noticeView.isVisible = true
    }

    private fun updateViews() {
        val application = application as LaciaApplication
        val wake = WakeWordSettings(this)

        statusView.text = StatusSummary.styled(this)

        wakeSummary.text = if (wake.enabled) {
            getString(R.string.config_wake_summary_on, wake.phraseForDisplay())
        } else {
            getString(R.string.config_wake_summary_off)
        }

        // The row's head line names the mode in the onboarding's own words; the state card above
        // carries the detail, which the mode now drives (hosted answers included).
        llmSummary.text = modeLabelText()

        val isDefault = AssistSetup.isDefaultAssistant(this)
        assistantSummary.text = getString(
            if (isDefault) R.string.config_assistant_yes else R.string.config_assistant_no,
        )
        assistantHint.isVisible = !isDefault

        languageSummary.text = OnboardingStore(this).languageLabel
            ?: getString(R.string.config_language_not_chosen)

        val personaLibrary = dev.lacia.app.settings.PersonaStore(this)
        val activePersona = personaLibrary.all().firstOrNull { it.id == personaLibrary.activeId() }
        personaSummary.text = activePersona?.name ?: getString(R.string.persona_summary_none)

        val peripherals = (application as LaciaApplication).peripherals
        val tracked = peripherals.devices.value
        val connected = tracked.count { it.link == PeripheralManager.Link.CONNECTED }
        devicesSummary.text = if (tracked.isEmpty()) {
            getString(R.string.config_devices_summary_none)
        } else {
            getString(R.string.config_devices_summary, tracked.size, connected)
        }
    }

    /** The provider mode, named exactly as the onboarding names its provider options. */
    private fun modeLabelText(): String = when (OnboardingStore(this).effectiveMode()) {
        OnboardingStore.MODE_OFFICIAL -> getString(R.string.onb_provider_official)
        OnboardingStore.MODE_SELF_HOSTED -> getString(R.string.onb_provider_selfhosted)
        OnboardingStore.MODE_NO_LLM -> getString(R.string.onb_provider_no_llm)
        else -> getString(R.string.onb_provider_llm_only)
    }

    private data class CadenceOption(
        val key: String,
        val title: Int,
        val description: Int,
        val tag: String,
    )

    /**
     * How chatty the phone agent narrates while it works: one radio per cadence preset, saved
     * immediately and picked up by the next task — no sub-screen, no recreate needed.
     */
    private fun bindCadenceRadios() {
        val settings = dev.lacia.app.settings.AssistantSettings(this)
        val group = findViewById<RadioGroup>(R.id.cadence_group)
        val rows = listOf(
            CadenceOption(dev.lacia.core.router.phone.SpeechCadence.KEY_MINIMAL, R.string.config_cadence_minimal, R.string.config_cadence_minimal_desc, "minimal"),
            CadenceOption(dev.lacia.core.router.phone.SpeechCadence.KEY_QUIET, R.string.config_cadence_quiet, R.string.config_cadence_quiet_desc, "quiet"),
            CadenceOption(dev.lacia.core.router.phone.SpeechCadence.KEY_STANDARD, R.string.config_cadence_standard, R.string.config_cadence_standard_desc, "standard"),
            CadenceOption(dev.lacia.core.router.phone.SpeechCadence.KEY_CHATTY, R.string.config_cadence_chatty, R.string.config_cadence_chatty_desc, "chatty"),
        )
        val density = resources.displayMetrics.density
        var restoring = true
        for (option in rows) {
            group.addView(RadioButton(this).apply {
                id = View.generateViewId()
                setTwoLineOption(getString(option.title), getString(option.description))
                minHeight = (density * 56).toInt()
                setPadding(0, (density * 10).toInt(), 0, (density * 10).toInt())
                buttonTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.onb_primary))
                setTextColor(getColor(R.color.onb_text_primary))
                this.tag = option.key
                if (settings.cadenceKey == option.key) isChecked = true
            })
        }
        restoring = false
        group.setOnCheckedChangeListener { _, checkedId ->
            if (restoring) return@setOnCheckedChangeListener
            val key = group.findViewById<View>(checkedId)?.tag?.toString()
            if (key != null) settings.cadenceKey = key
        }
    }

    /**
     * Builds the diagnostics package and hands it to a share sheet. The chooser decides where
     * it goes — a bug report the user sends themselves is the delivery mechanism, so the app
     * merely prepares the artifact and gets out of the way.
     */
    private fun shareDiagnostics() {
        val file = dev.lacia.app.settings.Diagnostics.build(this)
        if (file == null) {
            notice(getString(R.string.config_diagnostics_failed))
            return
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(
            this,
            "$packageName.files",
            file,
        )
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(share, getString(R.string.config_diagnostics))) }
            .onFailure {
                notice(getString(R.string.config_diagnostics_failed))
            }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}
