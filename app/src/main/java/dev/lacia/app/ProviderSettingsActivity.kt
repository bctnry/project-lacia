package dev.lacia.app

import android.content.Context
import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import dev.lacia.app.LaciaLocale
import dev.lacia.app.onboarding.OnboardingStore
import dev.lacia.app.server.DeviceCredentials
import dev.lacia.app.settings.LlmSettings
import dev.lacia.core.router.ChatMessage
import dev.lacia.core.router.HostedServer
import dev.lacia.core.router.LlmConfig
import dev.lacia.core.router.LlmDelta
import dev.lacia.core.router.LlmProvider
import dev.lacia.core.router.LlmRequest
import dev.lacia.core.router.OpenAiCompatibleClient
import dev.lacia.core.router.X25519Math
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The onboarding LLM screen's spinner indices, kept identical so the entries map the same. */
private const val TYPE_OPENAI_LIKE = 0
private const val TYPE_ANTHROPIC = 1

// The Anthropic preset — there is no Anthropic-shaped runtime provider yet, so the choice is
// stored as a typed address on the OpenAI-shaped one (the probe still checks the combination
// first). Identical to the onboarding screen's behaviour.
private const val ANTHROPIC_PRESET = "https://api.anthropic.com/v1"

/**
 * The agent-ability provider, in settings, following the onboarding's provider step.
 *
 * The four options are the onboarding's own — its labels and explanation lines are reused — and
 * each option's own action applies the mode, exactly like the onboarding applies on its
 * CONTINUE and LOGIN buttons: pairing applies the hosted modes, TEST AND SAVE applies LLM-only,
 * the note's APPLY applies No LLM. Merely selecting a radio stores nothing; the checked radio
 * always ends up showing what reality holds.
 *
 * The hosted options share the onboarding's pairing mechanics: a dashboard pairing code, or an
 * account sign-in / sign-up that issues this device a single-use code (SERVER_API_DOC.md §1).
 * Unpairing keeps the recorded mode — the intent outlives the credential, and the status card
 * reports what is missing until pairing returns.
 */
class ProviderSettingsActivity : ComponentActivity() {

    private val store by lazy { OnboardingStore(this) }
    private val credentials by lazy { DeviceCredentials(this) }

    private lateinit var statusView: TextView
    private lateinit var explainView: TextView
    private lateinit var resultView: TextView
    private lateinit var errorView: TextView
    private lateinit var waitView: ProgressBar
    private lateinit var group: RadioGroup

    /** The draft choice: which option's expansion the user is looking at. */
    private var selectedOption: Option = Option.OFFICIAL
    private var job: Job? = null

    private enum class Option(val radioId: Int, val mode: String) {
        OFFICIAL(R.id.provider_mode_official, OnboardingStore.MODE_OFFICIAL),
        SELFHOSTED(R.id.provider_mode_selfhosted, OnboardingStore.MODE_SELF_HOSTED),
        LLM(R.id.provider_mode_llm, OnboardingStore.MODE_LLM_ONLY),
        NOLLM(R.id.provider_mode_nollm, OnboardingStore.MODE_NO_LLM),
    }

    private fun optionFor(mode: String?): Option =
        Option.entries.firstOrNull { it.mode == mode } ?: Option.LLM

    private fun optionForRadioButton(checkedId: Int): Option? =
        Option.entries.firstOrNull { it.radioId == checkedId }

    /**
     * One hosted pairing panel; the same layout is included twice, and every lookup runs from
     * the inclusion's root (the ids inside repeat per inclusion on purpose).
     */
    private inner class PairSection(rootId: Int, val option: Option, fixedUrl: String?) {

        val root: View = findViewById(rootId)
        private val host: String = fixedUrl ?: ""
        private val urlLabel: TextView = root.findViewById(R.id.pair_url_label)
        private val urlField: EditText = root.findViewById(R.id.pair_url)
        // Null only for the official section, whose address is fixed: the field is then hidden.
        private val typedUrlField: EditText? = urlField.takeIf { fixedUrl == null }
        private val pairedCard: View = root.findViewById(R.id.pair_paired_card)
        private val form: View = root.findViewById(R.id.pair_form)
        private val serverView: TextView = root.findViewById(R.id.pair_server)
        private val deviceView: TextView = root.findViewById(R.id.pair_device)
        private val emailView: TextView = root.findViewById(R.id.pair_account)
        private val codeField: EditText = root.findViewById(R.id.pair_code)
        private val emailField: EditText = root.findViewById(R.id.pair_email)
        private val passwordField: EditText = root.findViewById(R.id.pair_password)
        private val pairButton: Button = root.findViewById(R.id.pair_with_code)
        private val loginButton: Button = root.findViewById(R.id.pair_login)
        private val createButton: Button = root.findViewById(R.id.pair_create)
        private val signupNote: TextView = root.findViewById(R.id.pair_signup_note)
        private val unpairButton: Button = root.findViewById(R.id.pair_unpair)

        private var signupOpen = true
        private var probedUrl: String? = fixedUrl
        private var probeJob: Job? = null

        init {
            urlField.isVisible = typedUrlField != null
            urlLabel.isVisible = typedUrlField != null

            fun enableStates() {
                pairButton.isEnabled = codeField.text.isNotBlank()
                pairButton.alpha = if (pairButton.isEnabled) 1f else 0.45f
                val ready = emailField.text.isNotBlank() && passwordField.text.isNotBlank()
                loginButton.isEnabled = ready
                loginButton.alpha = if (ready) 1f else 0.45f
                createButton.isEnabled = ready && signupOpen
                createButton.alpha = if (createButton.isEnabled) 1f else 0.45f
            }

            codeField.doAfterTextChanged { enableStates() }
            emailField.doAfterTextChanged { enableStates() }
            passwordField.doAfterTextChanged { enableStates() }
            enableStates()

            fun serverUrl(): String =
                fixedUrl ?: typedUrlField?.text?.toString()?.trim().orEmpty()

            // What the deployment offers drives the CREATE button, exactly like onboarding: the
            // fixed official address is probed once at bind, the typed address re-probes gently
            // whenever it settles on a new value.
            fun probe(url: String) {
                probeJob?.cancel()
                val wanted = url
                probeJob = lifecycleScope.launch {
                    val info = runCatching {
                        withContext(Dispatchers.IO) { HostedServer(wanted).signupInfo() }
                    }.getOrNull()
                    if (wanted != probedUrl) return@launch
                    withContext(Dispatchers.Main) {
                        signupOpen = info == null || info.signUpOpen
                        signupNote.isVisible = info != null && !info.signUpOpen
                        enableStates()
                    }
                }
            }
            if (fixedUrl != null) probe(fixedUrl)
            typedUrlField?.doAfterTextChanged { text ->
                val url = text?.toString()?.trim().orEmpty()
                if (url == probedUrl) return@doAfterTextChanged
                probedUrl = url
                signupOpen = true
                signupNote.isVisible = false
                enableStates()
                probeJob?.cancel()
                probeJob = lifecycleScope.launch {
                    delay(800)
                    probe(url)
                }
            }

            pairButton.setOnClickListener {
                runPairing(this, HostedPairVia.Code(codeField.text?.toString()?.trim().orEmpty()), serverUrl())
            }
            loginButton.setOnClickListener {
                runPairing(
                    this,
                    HostedPairVia.Login(emailField.text?.toString()?.trim().orEmpty(), passwordField.text.toString()),
                    serverUrl(),
                )
            }
            createButton.setOnClickListener {
                runPairing(
                    this,
                    HostedPairVia.Create(emailField.text?.toString()?.trim().orEmpty(), passwordField.text.toString()),
                    serverUrl(),
                )
            }
            unpairButton.setOnClickListener { confirmUnpair(this) }

            refresh()
        }

        /**
         * Shows the paired card or the form: the card belongs to this option when the recorded
         * pairing points at its deployment — the official section claims the official address,
         * the self-hosted section claims anything else.
         */
        fun refresh() {
            val showCard = claimedForThisSection()
            pairedCard.isVisible = showCard
            form.isVisible = !showCard
            if (showCard) {
                serverView.text = credentials.serverUrl
                deviceView.text = credentials.deviceName.ifBlank { "—" }
                emailView.text = credentials.accountEmail.ifBlank { "—" }
            }
        }

        fun claimedForThisSection(): Boolean {
            if (!credentials.isPaired) return false
            val onOfficial = credentials.serverUrl == DeviceCredentials.OFFICIAL_URL
            return if (option == Option.OFFICIAL) onOfficial else !onOfficial
        }
    }

    private lateinit var officialSection: PairSection
    private lateinit var selfhostedSection: PairSection

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_provider_settings)
        DisplayInsets.applyToRoot(this, findViewById(R.id.provider_root))

        statusView = findViewById(R.id.provider_status)
        explainView = findViewById(R.id.provider_explain)
        resultView = findViewById(R.id.provider_result)
        errorView = findViewById(R.id.provider_error)
        waitView = findViewById(R.id.provider_wait)
        group = findViewById(R.id.provider_group)

        findViewById<TextView>(R.id.provider_back).setOnClickListener { finish() }

        officialSection = PairSection(
            R.id.provider_official_pair,
            Option.OFFICIAL,
            fixedUrl = DeviceCredentials.OFFICIAL_URL,
        )
        selfhostedSection = PairSection(
            R.id.provider_selfhosted_pair,
            Option.SELFHOSTED,
            fixedUrl = null,
        )

        bindLlmBlock()
        bindNoLlmBlock()

        // The entry's radio is the effective mode; checking it before the listener is attached
        // keeps the entry quiet.
        val entryOption = optionFor(store.effectiveMode())
        group.check(entryOption.radioId)
        group.setOnCheckedChangeListener { _, checkedId ->
            optionForRadioButton(checkedId)?.let { select(it) }
        }
        select(entryOption)

        refreshStatus()
    }

    override fun onDestroy() {
        job?.cancel()
        super.onDestroy()
    }

    /** Switches which option is under the knife; storing happens only in the option's action. */
    private fun select(option: Option) {
        selectedOption = option
        explainView.text = when (option) {
            Option.OFFICIAL -> getString(R.string.onb_explain_official)
            Option.SELFHOSTED -> getString(R.string.onb_explain_selfhosted)
            Option.LLM -> getString(R.string.onb_explain_llm_only)
            Option.NOLLM -> getString(R.string.onb_explain_no_llm)
        }
        findViewById<View>(R.id.provider_llm_block).isVisible = option == Option.LLM
        findViewById<View>(R.id.provider_official_block).isVisible = option == Option.OFFICIAL
        findViewById<View>(R.id.provider_selfhosted_block).isVisible = option == Option.SELFHOSTED
        findViewById<View>(R.id.provider_nollm_block).isVisible = option == Option.NOLLM

        // The checked radio follows reality after a completed action elsewhere, so the check is
        // re-applied quietly when the draft and the reality disagree.
        if (group.checkedRadioButtonId != option.radioId) {
            group.setOnCheckedChangeListener(null)
            group.check(option.radioId)
            group.setOnCheckedChangeListener { _, checkedId ->
                optionForRadioButton(checkedId)?.let { select(it) }
            }
        }
        officialSection.refresh()
        selfhostedSection.refresh()
    }

    private fun refreshStatus() {
        statusView.text = (application as LaciaApplication).llm.status
    }

    private fun showResult(message: String) {
        resultView.text = message
        resultView.isVisible = true
        errorView.isVisible = false
    }

    private fun showError(message: String) {
        errorView.text = message
        errorView.isVisible = true
    }

    // ------------------------------------------------------------- hosted pairing

    /** The three ways into a paired device, straight from the onboarding's form. */
    private sealed interface HostedPairVia {
        data class Code(val code: String) : HostedPairVia
        data class Login(val email: String, val password: String) : HostedPairVia
        data class Create(val email: String, val password: String) : HostedPairVia
    }

    private val deviceName: String
        get() = Build.MODEL?.ifBlank { null }?.take(64) ?: "Android device"

    private fun runPairing(section: PairSection, via: HostedPairVia, serverUrlIn: String) {
        val serverUrl = serverUrlIn.ifBlank { return }
        job?.cancel()
        waitView.isVisible = true
        errorView.isVisible = false

        job = lifecycleScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    val server = HostedServer(serverUrl)
                    val grant = when (via) {
                        is HostedPairVia.Code ->
                            server.pair(via.code, deviceName, credentials.ensureLayerBKeyPair())
                        is HostedPairVia.Login ->
                            accountChain(server, server.login(via.email, via.password))
                        is HostedPairVia.Create ->
                            accountChain(server, server.signup(via.email, via.password))
                    }
                    grant
                }
            }
            withContext(Dispatchers.Main) {
                waitView.isVisible = false
                outcome.fold(
                    onSuccess = { grant ->
                        credentials.save(
                            serverUrl,
                            grant.deviceId,
                            grant.deviceToken,
                            deviceName,
                            when (via) {
                                is HostedPairVia.Login -> via.email
                                is HostedPairVia.Create -> via.email
                                is HostedPairVia.Code -> ""
                            },
                            grant.layerAPublicRaw?.let { bytes -> X25519Math.base64Url(bytes) }.orEmpty(),
                        )
                        store.providerMode = section.option.mode
                        (application as LaciaApplication).llm.refresh()
                        // The bootstrap rides along with the pairing: personas, the account's
                        // language choices. If it fails now, the next home open retries (the
                        // pending marker below is only cleared by a successful run).
                        dev.lacia.app.settings.PersonaStore(this@ProviderSettingsActivity).pendingBootstrapSync = true
                        try {
                            val outcome = dev.lacia.app.server.BootstrapSync.run(this@ProviderSettingsActivity)
                            android.util.Log.i(
                                "Lacia.Sync",
                                "paired: ${outcome.personas} personas, settings updated at ${outcome.settingsUpdatedAt}",
                            )
                        } catch (failure: Throwable) {
                            if (failure is kotlinx.coroutines.CancellationException) throw failure
                            android.util.Log.w("Lacia.Sync", "fresh-install sync after pairing failed", failure)
                        }
                        refreshStatus()
                        select(section.option)
                        showResult(getString(R.string.provider_paired, serverUrl))
                    },
                    onFailure = { failure -> showError(pairingErrorMessage(failure)) },
                )
            }
        }
    }

    private fun confirmUnpair(section: PairSection) {
        val host = credentials.serverUrl
        android.app.AlertDialog.Builder(this)
            .setMessage(getString(R.string.provider_unpair_confirm, host))
            .setPositiveButton(R.string.provider_unpair) { dialog: DialogInterface, _ ->
                dialog.dismiss()
                credentials.clear()
                (application as LaciaApplication).llm.refresh()
                refreshStatus()
                section.refresh()
                showResult(getString(R.string.provider_unpaired))
            }
            .setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }
            .show()
    }

    /** The doc's error classes, in the UI's own words — the same mapping the onboarding uses. */
    private fun pairingErrorMessage(failure: Throwable): String = when (failure) {
        is HostedServer.HostedServerException -> when (failure.errorClass) {
            "pairingRejected" -> getString(R.string.onb_err_pairing_rejected)
            "rateLimited" -> getString(R.string.onb_err_rate_limited)
            "signupClosed" -> getString(R.string.onb_err_signup_closed)
            "emailTaken" -> getString(R.string.onb_err_email_taken)
            "auth" -> getString(R.string.onb_err_bad_login)
            else -> getString(R.string.onb_err_generic)
        }
        is java.io.IOException -> getString(R.string.onb_err_unreachable)
        else -> getString(R.string.onb_err_generic)
    }

    /**
     * The self-service chain: the session from sign-up or sign-in issues a single-use pairing
     * code, and the usual pairing POST turns it into the device token.
     */
    private suspend fun accountChain(
        server: HostedServer,
        session: HostedServer.AccountSession,
    ): HostedServer.PairingResult =
        server.pair(
            server.issuePairingCode(session.sessionCookie),
            deviceName,
            credentials.ensureLayerBKeyPair(),
        )

    // ------------------------------------------------------------- LLM-only block

    private fun bindLlmBlock() {
        val type = findViewById<Spinner>(R.id.provider_llm_type)
        val urlField = findViewById<EditText>(R.id.provider_llm_url)
        findViewById<EditText>(R.id.provider_llm_key).inputType =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD

        type.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                // Preset addresses per API type, the way the onboarding screen hints them.
                urlField.hint = when (position) {
                    TYPE_ANTHROPIC -> ANTHROPIC_PRESET
                    else -> LlmProvider.OPENAI.defaultBaseUrl
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        bindLoadedSettings()

        findViewById<Button>(R.id.provider_llm_save).setOnClickListener { testAndSaveLlm() }
        findViewById<Button>(R.id.provider_llm_save_untested).setOnClickListener {
            val settings = currentLlmSettings()
            val config = LlmConfig.resolve(settings.providerId, settings.baseUrl, settings.model, settings.apiKey)
            if (config is LlmConfig.Disabled) {
                showError(getString(R.string.settings2_cannot_test, config.reason))
            } else {
                saveLlm(settings)
                showResult(getString(R.string.settings2_untested_saved))
            }
        }
        findViewById<TextView>(R.id.provider_llm_reset).setOnClickListener {
            (application as LaciaApplication).llmSettings.clear()
            (application as LaciaApplication).llm.refresh()
            bindLoadedSettings()
            refreshStatus()
            showResult(getString(R.string.settings2_reset_done))
        }
    }

    private fun bindLoadedSettings() {
        val settings = (application as LaciaApplication).llmSettings.load()
        // The stored provider id has no spinner entry of its own; the onboarding form works on
        // API shapes, and OpenAI-like covers the OpenAI preset and any typed address.
        findViewById<Spinner>(R.id.provider_llm_type).setSelection(TYPE_OPENAI_LIKE)
        findViewById<EditText>(R.id.provider_llm_url).setText(settings.baseUrl)
        findViewById<EditText>(R.id.provider_llm_model).setText(settings.model)
        findViewById<EditText>(R.id.provider_llm_key).setText(settings.apiKey)
    }

    private fun currentLlmSettings(): LlmSettings {
        val type = findViewById<Spinner>(R.id.provider_llm_type).selectedItemPosition
        val url = findViewById<EditText>(R.id.provider_llm_url).text?.toString()?.trim().orEmpty()
        val model = findViewById<EditText>(R.id.provider_llm_model).text?.toString()?.trim().orEmpty()
        val key = findViewById<EditText>(R.id.provider_llm_key).text?.toString()?.trim().orEmpty()
        // A blank key selects the only keyless provider, which keeps typed Ollama addresses
        // workable; a key selects the matching preset, or the OpenAI-shaped one for anything
        // else. Anthropic has no runtime provider yet, so its choice is stored as a typed
        // address on the OpenAI-shaped provider.
        val providerId = when {
            type == TYPE_ANTHROPIC -> LlmProvider.OPENAI.id
            key.isBlank() -> LlmProvider.OLLAMA_LOCAL.id
            else -> LlmProvider.entries
                .firstOrNull { it.defaultBaseUrl.equals(url, ignoreCase = true) }?.id
                ?: LlmProvider.OPENAI.id
        }
        return LlmSettings(providerId, url, model, key)
    }

    private fun testAndSaveLlm() {
        val settings = currentLlmSettings()
        val config = LlmConfig.resolve(settings.providerId, settings.baseUrl, settings.model, settings.apiKey)
        if (config is LlmConfig.Disabled) {
            showError(getString(R.string.settings2_cannot_test, config.reason))
            return
        }
        config as LlmConfig.Ready

        job?.cancel()
        setLlmButtonsEnabled(false)
        waitView.isVisible = true
        resultView.text = getString(R.string.settings2_saving)

        job = lifecycleScope.launch {
            val answer = runCatching {
                withContext(Dispatchers.IO) {
                    OpenAiCompatibleClient(
                        baseUrl = config.baseUrl,
                        apiKey = config.apiKey,
                        model = config.model,
                        timeoutMs = 60_000,
                    ).stream(
                        LlmRequest(
                            system = "Reply with exactly one word.",
                            messages = listOf(ChatMessage.user("Say OK")),
                        ),
                    ).toList().filterIsInstance<LlmDelta.Text>().joinToString("") { it.value }
                }
            }
            waitView.isVisible = false
            setLlmButtonsEnabled(true)
            answer.fold(
                onSuccess = { text ->
                    if (text.isBlank()) {
                        showError(getString(R.string.settings2_test_empty))
                    } else {
                        saveLlm(settings)
                        showResult(getString(R.string.settings2_test_ok, text))
                    }
                },
                onFailure = { failure ->
                    showError(getString(R.string.settings2_test_failed, failure.message.orEmpty()))
                },
            )
        }
    }

    private fun saveLlm(settings: LlmSettings) {
        val application = application as LaciaApplication
        application.llmSettings.save(settings)
        store.providerMode = OnboardingStore.MODE_LLM_ONLY
        application.llm.refresh()
        refreshStatus()
        select(Option.LLM)
    }

    private fun setLlmButtonsEnabled(enabled: Boolean) {
        listOf(
            R.id.provider_llm_save,
            R.id.provider_llm_save_untested,
            R.id.provider_llm_reset,
        ).forEach { id ->
            val view = findViewById<View>(id)
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else 0.45f
        }
    }

    // ------------------------------------------------------------- no-LLM block

    private fun bindNoLlmBlock() {
        findViewById<Button>(R.id.provider_nollm_apply).setOnClickListener {
            // The typed model fields are kept: switching back to LLM-only restores them.
            store.providerMode = OnboardingStore.MODE_NO_LLM
            (application as LaciaApplication).llm.refresh()
            refreshStatus()
            showResult(getString(R.string.provider_nollm_done))
        }
    }
}
