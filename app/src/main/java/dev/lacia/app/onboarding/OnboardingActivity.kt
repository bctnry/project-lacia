package dev.lacia.app.onboarding

import android.Manifest
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import dev.lacia.app.LaciaApplication
import dev.lacia.app.BuildConfig
import dev.lacia.app.DisplayInsets
import dev.lacia.app.HomeActivity
import dev.lacia.app.LaciaLocale
import dev.lacia.app.R
import dev.lacia.app.accessibility.PhoneUseService
import dev.lacia.app.onboarding.OnboardingFlow.Provider
import dev.lacia.app.onboarding.OnboardingFlow.Step
import dev.lacia.app.onboarding.OnboardingFlow.WakeRoute
import dev.lacia.app.settings.LlmSettings
import dev.lacia.app.server.DeviceCredentials
import dev.lacia.app.voice.AssistSetup
import dev.lacia.core.router.HostedServer
import org.json.JSONObject
import dev.lacia.core.router.X25519Math
import dev.lacia.app.wake.WakeSampleRecorder
import dev.lacia.app.wake.WakeWordService
import dev.lacia.app.wake.WakeWordSettings
import dev.lacia.core.asr.AsrEvent
import dev.lacia.core.audio.AdaptiveVad
import dev.lacia.core.audio.AudioCapture
import dev.lacia.core.router.ChatMessage
import dev.lacia.core.router.LlmConfig
import dev.lacia.core.router.LlmDelta
import dev.lacia.core.router.LlmProvider
import dev.lacia.core.router.LlmRequest
import dev.lacia.core.router.OpenAiCompatibleClient
import dev.lacia.core.wake.PhraseGateHotwordDetector
import dev.lacia.core.wake.PhraseMatcher
import dev.lacia.core.wake.TrainedHotwordDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The first-run onboarding of PROTOTYPE.svg, wired to what the app already has.
 *
 * One activity hosts every screen; the twelve screens are separate layouts inflated into one
 * container, so transitions can follow the sketch's choreography (a screen slides up while it
 * fades in, and slides back down when returning) without stacking activities.
 *
 * Parts of the sketch are wired to real machinery:
 * - LLM-only saves through [dev.lacia.app.settings.LlmSettingsStore] and probes the entered
 *   endpoint with the same client the assistant uses, like the settings screen's "test".
 * - Self-hosted probes the typed address for plain reachability; no server API exists yet, so any
 *   response at all counts as reachable.
 * - Wake training runs the three-recording phrase enrolment the wake settings screen runs: a
 *   custom phrase is recorded with [WakeSampleRecorder] and stored as what the recogniser heard,
 *   the built-in phrase is checked with the trained detector itself.
 * - Verification ("feel free to call it") runs the matching detector in-process.
 * - The final screen hands off to the system assistant picker, then starts the real wake service,
 *   so leaving onboarding leaves a running assistant.
 *
 * Parts the sketch specifies but nothing can answer yet stay visibly dead ends rather than being
 * faked: there is no official server address (its reachability check therefore always lands in
 * the failure state the sketch drew for exactly that case), SCAN QR has no pairing protocol, and
 * no account system exists to log into — those buttons stay disabled.
 */
class OnboardingActivity : ComponentActivity() {

    private val screens = HashMap<Step, View>()
    private var step: Step? = null
    private var provider: Provider? = null
    private var wakeRoute: WakeRoute? = null

    /** The phrase typed on setup 2-1a; every training attempt is judged against it. */
    private var wakePhraseDraft = ""
    private var openedAssistantSettings = false

    private var listenJob: Job? = null
    private var checkJob: Job? = null

    private lateinit var container: FrameLayout
    private lateinit var store: OnboardingStore

    private var selectedLanguage: OnboardingLanguage? = null
    private val languageRows = ArrayList<Pair<OnboardingLanguage, RadioButton>>()

    private val micPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            when (step) {
                Step.WAKE_TRAIN -> startTraining()
                Step.WAKE_VERIFY -> startVerify()
                else -> {}
            }
        } else {
            statusMessage(getString(R.string.wake_needs_microphone))
        }
    }

    override fun attachBaseContext(newBase: Context) {
        // Resources follow the language chosen on the flow's own first screen (see LaciaLocale).
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_onboarding)
        DisplayInsets.applyToRoot(this, findViewById(R.id.onb_container))
        container = findViewById(R.id.onb_container)
        store = OnboardingStore(this)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!goBack()) finish()
                }
            },
        )

        // Where to enter: an in-flow language switch hands its next step across recreate(),
        // then the debug-build screen jump applies, then the top of the flow.
        val entry = recreationEntryStep
            ?: intent?.getStringExtra(EXTRA_STEP)?.takeIf { BuildConfig.DEBUG }?.let { wanted ->
                Step.entries.firstOrNull { it.name == wanted }
            }
            ?: Step.LANGUAGE
        recreationEntryStep = null
        show(entry)
    }

    public override fun onResume() {
        super.onResume()
        when (step) {
            Step.MIC_NOTICE -> if (hasMicrophone()) show(OnboardingFlow.afterLanguage(true))
            Step.WAKE_TRAIN -> if (listenJob == null) {
                resetTrainingUi()
                startTraining()
            }
            Step.WAKE_VERIFY -> if (listenJob == null) {
                resetVerifyUi()
                startVerify()
            }
            Step.PHONE_CONTROL -> if (phoneControlEnabled()) show(Step.DONE)
            Step.DONE -> if (openedAssistantSettings) completeAndExit()
            else -> {}
        }
    }

    public override fun onStop() {
        // The microphone must not stay captured while the app is in the background.
        cancelListening()
        super.onStop()
    }

    override fun onDestroy() {
        listenJob?.cancel()
        checkJob?.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------- navigation

    /** The prototype's own back graph; false means the flow has no earlier screen. */
    private fun goBack(): Boolean {
        val current = step ?: return false
        return OnboardingFlow.backTarget(current)?.let { show(it) } ?: false
    }

    private fun show(target: Step): Boolean {
        if (target == step) return true
        cancelListening()

        val previous = step?.let { screens[it] }
        val view = screen(target)
        step = target

        when (target) {
            // Only fill the address the first time; a value already typed survives a Return.
            Step.SELF_HOSTED_LOGIN -> {
                val field = view.findViewById<EditText>(R.id.onb_self_url)
                if (field.text.isNullOrBlank()) field.setText(deviceCredentials.serverUrl)
            }
            Step.WAKE_TRAIN -> {
                resetTrainingUi()
                startTraining()
            }
            Step.WAKE_VERIFY -> {
                resetVerifyUi()
                startVerify()
            }
            else -> {}
        }

        crossfade(previous, view)
        return true
    }

    /** Entering a screen slides it up while it fades in, as the prototype's choreography asks. */
    private fun crossfade(previous: View?, target: View) {
        previous?.animate()?.alpha(0f)?.setDuration(160)?.withEndAction {
            previous.visibility = View.GONE
            previous.alpha = 1f
        }?.start()

        target.visibility = View.VISIBLE
        // A step shown from the cache must get the current insets re-dispatched: its earlier
        // ime pads belong to the moment it was last on screen.
        ViewCompat.requestApplyInsets(target)
        target.alpha = 0f
        target.translationY = 48f
        target.animate().alpha(1f).translationY(0f).setDuration(220).start()
    }

    // ------------------------------------------------------------- screen construction

    private fun screen(target: Step): View {
        screens[target]?.let { return it }
        val view = layoutInflater.inflate(LAYOUTS.getValue(target), container, false)
        container.addView(view)
        // A step built while the keyboard (or a bar inset) is live missed every dispatch: ask
        // for the current insets to flow through the step's subtree right now.
        ViewCompat.requestApplyInsets(view)
        screens[target] = view
        when (target) {
            Step.LANGUAGE -> bindLanguage(view)
            Step.MIC_NOTICE -> bindMicNotice(view)
            Step.PROVIDER -> bindProvider(view)
            Step.OFFICIAL_LOGIN -> bindOfficialLogin(view)
            Step.SELF_HOSTED_LOGIN -> bindSelfHostedLogin(view)
            Step.LLM_ONLY -> bindLlmOnly(view)
            Step.NO_LLM -> bindNoLlm(view)
            Step.WAKE_SELECT -> bindWakeSelect(view)
            Step.WAKE_CUSTOM -> bindWakeCustom(view)
            Step.WAKE_TRAIN -> bindWakeTrain(view)
            Step.WAKE_VERIFY -> bindWakeVerify(view)
            Step.PHONE_CONTROL -> bindPhoneControl(view)
            Step.DONE -> bindDone(view)
        }
        return view
    }

    private fun bindLanguage(view: View) {
        val list = view.findViewById<LinearLayout>(R.id.onb_lang_list)
        val continueButton = view.findViewById<Button>(R.id.onb_language_continue)
        // Unavailable until a row is chosen; the greyed-out look must match, so the visual state
        // is set here rather than trusted to the XML's enabled flag alone.
        setEnabledLooks(continueButton, false)

        for (language in OnboardingLanguage.ALL) {
            val row = RadioButton(this)
            row.text = language.label
            row.textSize = 16f
            row.minimumHeight = dp(52f).toInt()
            row.setPadding(dp(12f).toInt(), 0, dp(12f).toInt(), 0)
            row.background = ContextCompat.getDrawable(this@OnboardingActivity, R.drawable.onb_row_selectable)
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4f).toInt() }
            row.setTextColor(ContextCompat.getColor(this@OnboardingActivity, R.color.onb_text_primary))
            row.buttonTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this@OnboardingActivity, R.color.onb_primary),
            )
            row.setOnClickListener {
                // The tap already flipped this row (CompoundButton toggles on click), and a
                // RadioGroup would fight with manual clearing; the plain layout plus a forced
                // end-state is what keeps a selection standing. Exactly one row ends checked.
                languageRows.forEach { (_, other) -> other.isChecked = other === row }
                selectedLanguage = language
                setEnabledLooks(continueButton, true)
            }
            languageRows.add(language to row)
            list.addView(row)
        }

        view.findViewById<EditText>(R.id.onb_search).doAfterTextChanged { text ->
            languageRows.forEach { (language, row) ->
                row.isVisible = language.matches(text.toString())
            }
            // A selection the query no longer matches is not a selection on screen.
            val chosen = selectedLanguage
            if (chosen != null && !chosen.matches(text.toString())) {
                languageRows.forEach { (_, row) -> row.isChecked = false }
                selectedLanguage = null
                setEnabledLooks(continueButton, false)
            }
        }

        continueButton.setOnClickListener {
            val language = selectedLanguage ?: return@setOnClickListener
            store.language = language.tag
            store.languageLabel = language.label
            // The rest of the flow must speak the chosen language immediately — the prototype's
            // note says the very next screen follows the preference. Resources re-resolve on
            // recreation, when attachBaseContext applies the freshly stored tag, so hand the
            // next step across it and rebuild there instead of inflating under the old locale.
            recreationEntryStep = OnboardingFlow.afterLanguage(hasMicrophone())
            recreate()
        }
    }

    private fun bindMicNotice(view: View) {
        view.findViewById<Button>(R.id.onb_mic_open_settings).setOnClickListener {
            // The prototype's PERMISSION SETTINGS: the phone's own panel for this app.
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null),
                    ),
                )
            }
        }
    }

    private fun bindProvider(view: View) {
        view.findViewById<TextView>(R.id.onb_provider_back).setOnClickListener { show(Step.LANGUAGE) }
        val group = view.findViewById<RadioGroup>(R.id.onb_provider_group)
        val explain = view.findViewById<TextView>(R.id.onb_provider_explain)
        val error = view.findViewById<TextView>(R.id.onb_provider_error)
        val continueButton = view.findViewById<Button>(R.id.onb_provider_continue)

        setEnabledLooks(continueButton, false)
        group.setOnCheckedChangeListener { _, checked ->
            val chosen = when (checked) {
                R.id.onb_provider_official -> Provider.OFFICIAL
                R.id.onb_provider_selfhosted -> Provider.SELF_HOSTED
                R.id.onb_provider_llm_only -> Provider.LLM_ONLY
                R.id.onb_provider_no_llm -> Provider.NO_LLM
                else -> null
            } ?: return@setOnCheckedChangeListener
            provider = chosen

            explain.setText(
                when (chosen) {
                    Provider.OFFICIAL -> R.string.onb_explain_official
                    Provider.SELF_HOSTED -> R.string.onb_explain_selfhosted
                    Provider.LLM_ONLY -> R.string.onb_explain_llm_only
                    Provider.NO_LLM -> R.string.onb_explain_no_llm
                },
            )
            setEnabledLooks(continueButton, true)
        }

        continueButton.setOnClickListener {
            val chosen = provider ?: return@setOnClickListener
            // SERVER_API_DOC.md §1: the pairing (or sign-in, or self-registration) screen.
            if (chosen == Provider.NO_LLM) configureNoLlm()
            show(OnboardingFlow.afterProvider(chosen))
        }
    }

    /**
     * The official (setup 1-1a) and self-hosted (setup 1-2a) screens share one real flow per
     * SERVER_API_DOC.md: a single-use pairing code from the dashboard, or an account session
     * that issues the code to itself — sign in, or self-register right here. Once any of the
     * three pairs, the device credential is stored and the flow moves to the wake phrase.
     */
    private fun bindOfficialLogin(view: View) =
        bindPairScreen(
            view,
            step = Step.OFFICIAL_LOGIN,
            fixedUrl = DeviceCredentials.OFFICIAL_URL,
            urlField = null,
            backId = R.id.onb_official_back,
            codeFieldId = R.id.onb_pair_code,
            pairButtonId = R.id.onb_pair_with_code,
            emailFieldId = R.id.onb_official_email,
            passwordFieldId = R.id.onb_official_password,
            loginButtonId = R.id.onb_official_login,
            createButtonId = R.id.onb_official_create,
            noteId = R.id.onb_official_signup_note,
            errorId = R.id.onb_official_error,
            waitId = R.id.onb_official_wait,
        )

    private fun bindSelfHostedLogin(view: View) =
        bindPairScreen(
            view,
            step = Step.SELF_HOSTED_LOGIN,
            fixedUrl = null,
            urlField = view.findViewById(R.id.onb_self_url),
            backId = R.id.onb_self_back,
            codeFieldId = R.id.onb_pair_code,
            pairButtonId = R.id.onb_pair_with_code,
            emailFieldId = R.id.onb_self_email,
            passwordFieldId = R.id.onb_self_password,
            loginButtonId = R.id.onb_self_login,
            createButtonId = R.id.onb_self_create,
            noteId = R.id.onb_self_signup_note,
            errorId = R.id.onb_self_error,
            waitId = R.id.onb_self_wait,
        )

    private fun bindPairScreen(
        view: View,
        step: Step,
        fixedUrl: String?,
        urlField: EditText?,
        backId: Int,
        codeFieldId: Int,
        pairButtonId: Int,
        emailFieldId: Int,
        passwordFieldId: Int,
        loginButtonId: Int,
        createButtonId: Int,
        noteId: Int,
        errorId: Int,
        waitId: Int,
    ) {
        view.findViewById<TextView>(backId).setOnClickListener { show(Step.PROVIDER) }

        val codeField = view.findViewById<EditText>(codeFieldId)
        val pairButton = view.findViewById<Button>(pairButtonId)
        val emailField = view.findViewById<EditText>(emailFieldId)
        val passwordField = view.findViewById<EditText>(passwordFieldId)
        val loginButton = view.findViewById<Button>(loginButtonId)
        val createButton = view.findViewById<Button>(createButtonId)

        setEnabledLooks(loginButton, false)
        setEnabledLooks(createButton, false)
        codeField.doAfterTextChanged { text -> setEnabledLooks(pairButton, !text.isNullOrEmpty()) }
        emailField.doAfterTextChanged {
            accountFieldsChanged(emailField, passwordField, loginButton, createButton, step)
        }
        passwordField.doAfterTextChanged {
            accountFieldsChanged(emailField, passwordField, loginButton, createButton, step)
        }

        // The create-account button is only worth enabling when the deployment accepts sign-ups;
        // /v1/dashboard/signup-info is public and free, and a failed probe simply leaves the
        // decision to the chain below. A self-hosted screen's address can change after binding,
        // so the probe re-runs — gently — whenever the URL field settles on a new value.
        var probedUrl: String? = fixedUrl
        var probeJob: kotlinx.coroutines.Job? = null
        if (fixedUrl != null && urlField == null) {
            probeJob = lifecycleScope.launch {
                val info = runCatching {
                    withContext(Dispatchers.IO) { HostedServer(fixedUrl).signupInfo() }
                }.getOrNull()
                withContext(Dispatchers.Main) {
                    signUpOpenByPairScreen[step] = info == null || info.signUpOpen
                    view.findViewById<TextView>(noteId).isVisible =
                        info != null && !info.signUpOpen
                    accountFieldsChanged(emailField, passwordField, loginButton, createButton, step)
                }
            }
        } else {
            signUpOpenByPairScreen[step] = true
        }

        fun serverUrl(): String = urlOf(fixedUrl, urlField)

        urlField?.doAfterTextChanged { text ->
            val url = text?.toString()?.trim().orEmpty()
            if (url == probedUrl) return@doAfterTextChanged
            probedUrl = url
            // An edited address invalidates the probed state: optimistic again until re-probed.
            signUpOpenByPairScreen[step] = true
            view.findViewById<TextView>(noteId).isVisible = false
            accountFieldsChanged(emailField, passwordField, loginButton, createButton, step)
            probeJob?.cancel()
            probeJob = lifecycleScope.launch {
                kotlinx.coroutines.delay(800)
                val info = runCatching {
                    withContext(Dispatchers.IO) { HostedServer(url).signupInfo() }
                }.getOrNull()
                withContext(Dispatchers.Main) {
                    if (url != probedUrl) return@withContext
                    signUpOpenByPairScreen[step] = info == null || info.signUpOpen
                    view.findViewById<TextView>(noteId).isVisible =
                        info != null && !info.signUpOpen
                    accountFieldsChanged(emailField, passwordField, loginButton, createButton, step)
                }
            }
        }

        pairButton.setOnClickListener {
            runPairing(
                view, step, pairButton, loginButton, createButton, codeField,
                emailField, passwordField, errorId, waitId, serverUrl(),
                PairVia.Code(codeField.text?.toString()?.trim().orEmpty()),
            )
        }
        loginButton.setOnClickListener {
            runPairing(
                view, step, pairButton, loginButton, createButton, codeField,
                emailField, passwordField, errorId, waitId, serverUrl(),
                PairVia.Login(emailField.text?.toString()?.trim().orEmpty(), passwordField.text?.toString().orEmpty()),
            )
        }
        createButton.setOnClickListener {
            runPairing(
                view, step, pairButton, loginButton, createButton, codeField,
                emailField, passwordField, errorId, waitId, serverUrl(),
                PairVia.Create(emailField.text?.toString()?.trim().orEmpty(), passwordField.text?.toString().orEmpty()),
            )
        }
    }

    private fun accountFieldsChanged(
        emailField: EditText,
        passwordField: EditText,
        loginButton: Button,
        createButton: Button,
        step: Step,
    ) {
        val ready = emailField.text?.isNotBlank() == true && passwordField.text?.isNotBlank() == true
        setEnabledLooks(loginButton, ready)
        setEnabledLooks(createButton, ready && (signUpOpenByPairScreen[step] ?: true))
    }

    /** Per-screen sign-up state, probed when the screen was bound (signup-info is public). */
    private val signUpOpenByPairScreen = HashMap<Step, Boolean>()

    private fun urlOf(fixedUrl: String?, urlField: EditText?): String =
        fixedUrl ?: urlField?.text?.toString()?.trim().orEmpty()

    /** The three ways into a paired device: a dashboard code, a sign-in, or a fresh account. */
    private sealed interface PairVia {
        data class Code(val code: String) : PairVia
        data class Login(val email: String, val password: String) : PairVia
        data class Create(val email: String, val password: String) : PairVia
    }

    private data class PairSuccess(
        val deviceId: Long,
        val deviceToken: String,
        val layerAPublicRaw: ByteArray?,
        val email: String,
    )

    private val deviceCredentials by lazy { dev.lacia.app.server.DeviceCredentials(this) }

    private fun runPairing(
        view: View,
        step: Step,
        pairButton: Button,
        loginButton: Button,
        createButton: Button,
        codeField: EditText,
        emailField: EditText,
        passwordField: EditText,
        errorId: Int,
        waitId: Int,
        serverUrl: String,
        via: PairVia,
    ) {
        val buttons = listOf(pairButton, loginButton, createButton)
        checkJob?.cancel()
        view.findViewById<ProgressBar>(waitId).isVisible = true
        buttons.forEach { it.isEnabled = false; it.alpha = 0.45f }
        view.findViewById<TextView>(errorId).isVisible = false

        val deviceName = android.os.Build.MODEL?.ifBlank { null }?.take(64) ?: "Android device"

        checkJob = lifecycleScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    val server = HostedServer(serverUrl)
                    val grant = when (via) {
                        is PairVia.Code -> server.pair(via.code, deviceName, deviceCredentials.ensureLayerBKeyPair())
                        is PairVia.Login -> accountChain(server, deviceName, server.login(via.email, via.password))
                        is PairVia.Create -> accountChain(server, deviceName, server.signup(via.email, via.password))
                    }
                    PairSuccess(
                        deviceId = grant.deviceId,
                        deviceToken = grant.deviceToken,
                        layerAPublicRaw = grant.layerAPublicRaw,
                        email = (via as? PairVia.Login)?.email ?: (via as? PairVia.Create)?.email.orEmpty(),
                    )
                }
            }

            withContext(Dispatchers.Main) {
                view.findViewById<ProgressBar>(waitId).isVisible = false
                outcome.fold(
                    onSuccess = { success ->
                        deviceCredentials.save(
                            serverUrl,
                            success.deviceId,
                            success.deviceToken,
                            deviceName,
                            success.email,
                            success.layerAPublicRaw?.let(X25519Math::base64Url).orEmpty(),
                        )
                        // The provider decision is recorded: official and self-hosted pair the
                        // same way and differ only in the deployment they belong to, so the
                        // completed screen names the mode.
                        OnboardingStore(this@OnboardingActivity).providerMode =
                            if (step == Step.OFFICIAL_LOGIN) {
                                OnboardingStore.MODE_OFFICIAL
                            } else {
                                OnboardingStore.MODE_SELF_HOSTED
                            }
                        syncAccountAfterPairing(serverUrl)
                        show(OnboardingFlow.afterSetup())
                    },
                    onFailure = { failure ->
                        // Re-open the form for a corrected attempt; the screen stays put.
                        buttons.forEach { button -> setEnabledLooks(button, true) }
                        setEnabledLooks(pairButton, codeField.text.isNotBlank())
                        accountFieldsChanged(emailField, passwordField, loginButton, createButton, step)
                        if (failure is HostedServer.HostedServerException &&
                            failure.errorClass == "emailVerificationRequired"
                        ) {
                            showCheckEmailDialog(serverUrl, (via as? PairVia.Create)?.email.orEmpty())
                        } else {
                            val errorText = view.findViewById<TextView>(errorId)
                            errorText.text = pairingErrorMessage(failure)
                            errorText.isVisible = true
                        }
                    },
                )
            }
        }
    }

    /**
     * The account exists but cannot be paired until its inbox is confirmed. The dialog
     * names the address, offers a re-send, and leaves the sign-in form available.
     */
    private fun showCheckEmailDialog(serverUrl: String, email: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle(R.string.onb_email_verify_title)
            .setMessage(getString(R.string.onb_email_verify_message, email))
            .setPositiveButton(R.string.onb_email_verify_resend) { _, _ ->
                lifecycleScope.launch {
                    val sent = runCatching {
                        withContext(Dispatchers.IO) { HostedServer(serverUrl).resendConfirmation(email) }
                    }
                    Toast.makeText(
                        this@OnboardingActivity,
                        if (sent.isSuccess) R.string.onb_email_verify_resend_sent else R.string.onb_email_verify_resend_failed,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            .setNegativeButton(R.string.onb_email_verify_back, null)
            .show()
    }

    /** The doc's error classes, in the UI's own words; transport failures get the address line. */
    private fun pairingErrorMessage(failure: Throwable): String = when (failure) {
        is HostedServer.HostedServerException -> when (failure.errorClass) {
            "pairingRejected" -> getString(R.string.onb_err_pairing_rejected)
            "rateLimited" -> getString(R.string.onb_err_rate_limited)
            "signupClosed" -> getString(R.string.onb_err_signup_closed)
            "emailTaken" -> getString(R.string.onb_err_email_taken)
            "emailVerificationRequired" -> getString(R.string.onb_err_verify_email)
            "auth" -> getString(R.string.onb_err_bad_login)
            else -> getString(R.string.onb_err_generic)
        }
        is java.io.IOException -> getString(R.string.onb_err_unreachable)
        else -> getString(R.string.onb_err_generic)
    }

    /**
     * The fresh-install bootstrap, right after pairing: one request brings the account
     * summary, the shared settings, and the persona library. The language chosen on this
     * device is offered as a default (the server keeps an existing value), and a language
     * already stored on the account is applied here so the screens after onboarding start
     * in it. Best-effort: a failure skips the bootstrap, never derails pairing.
     */
    private fun syncAccountAfterPairing(serverUrl: String) {
        lifecycleScope.launch {
            // The shared bootstrap: seeds the account with this device's language choices,
            // applies the account's values locally, and swaps the persona library in.
            try {
                val outcome = dev.lacia.app.server.BootstrapSync.run(this@OnboardingActivity)
                android.util.Log.i(
                    "Lacia.Sync",
                    "paired: ${outcome.personas} personas, settings updated at ${outcome.settingsUpdatedAt}",
                )
            } catch (failure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                android.util.Log.w("Lacia.Sync", "fresh-install sync after pairing failed", failure)
            }
        }
    }

    /**
     * The self-service chain for the account surfaces (SERVER_API_DOC.md §1, dashboard path):
     * the session the signup or login created issues this device its own single-use pairing
     * code, and the usual pairing POST turns it into the device token.
     */
    private fun accountChain(
        server: HostedServer,
        deviceName: String,
        session: HostedServer.AccountSession,
    ): HostedServer.PairingResult {
        val code = server.issuePairingCode(session.sessionCookie)
        return server.pair(code, deviceName, deviceCredentials.ensureLayerBKeyPair())
    }


    private fun bindLlmOnly(view: View) {
        view.findViewById<TextView>(R.id.onb_llm_back).setOnClickListener { show(Step.PROVIDER) }
        val type = view.findViewById<Spinner>(R.id.onb_llm_type)
        val urlField = view.findViewById<EditText>(R.id.onb_llm_url)

        type.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, position: Int, id: Long) {
                // Preset addresses, the way the settings screen hints its providers.
                urlField.hint = when (position) {
                    TYPE_ANTHROPIC -> ANTHROPIC_PRESET
                    else -> LlmProvider.OPENAI.defaultBaseUrl
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        view.findViewById<Button>(R.id.onb_llm_continue).setOnClickListener {
            configureLlmOnly(view)
        }
    }

    private fun bindNoLlm(view: View) {
        view.findViewById<TextView>(R.id.onb_nollm_back).setOnClickListener { show(Step.PROVIDER) }
        view.findViewById<Button>(R.id.onb_nollm_continue).setOnClickListener {
            configureNoLlm()
            show(OnboardingFlow.afterSetup())
        }
    }

    private fun bindWakeSelect(view: View) {
        view.findViewById<TextView>(R.id.onb_wake_back).setOnClickListener { show(Step.PROVIDER) }
        val group = view.findViewById<RadioGroup>(R.id.onb_wake_group)
        val continueButton = view.findViewById<Button>(R.id.onb_wake_continue)

        setEnabledLooks(continueButton, false)
        group.setOnCheckedChangeListener { _, checked ->
            setEnabledLooks(continueButton, true)
            // The sketch: with the built-in phrase chosen, the button registers the voice.
            when (checked) {
                R.id.onb_wake_builtin -> continueButton.setText(R.string.onb_register_voice)
                else -> continueButton.setText(R.string.onb_continue)
            }
        }

        continueButton.setOnClickListener {
            val route = when (group.checkedRadioButtonId) {
                R.id.onb_wake_builtin -> WakeRoute.BUILT_IN
                R.id.onb_wake_custom -> WakeRoute.CUSTOM
                else -> return@setOnClickListener
            }
            wakeRoute = route
            show(OnboardingFlow.afterWakeSelect(route))
        }
    }

    private fun bindWakeCustom(view: View) {
        view.findViewById<TextView>(R.id.onb_wakecustom_back)
            .setOnClickListener { show(Step.WAKE_SELECT) }
        val phraseField = view.findViewById<EditText>(R.id.onb_wakecustom_phrase)
        val confirm = view.findViewById<Button>(R.id.onb_wakecustom_confirm)
        setEnabledLooks(confirm, false)
        phraseField.doAfterTextChanged { text ->
            setEnabledLooks(confirm, !text.isNullOrEmpty())
        }
        confirm.setOnClickListener {
            // The typed phrase is what every attempt below is judged against.
            wakePhraseDraft = phraseField.text?.toString()?.trim().orEmpty()
            wakeRoute = WakeRoute.CUSTOM
            show(OnboardingFlow.afterWakeCustom())
        }
    }

    private fun bindWakeTrain(view: View) {
        view.findViewById<TextView>(R.id.onb_train_back)
            .setOnClickListener { show(Step.WAKE_SELECT) }
        view.findViewById<Button>(R.id.onb_train_continue).setOnClickListener {
            show(OnboardingFlow.afterWakeTrain())
        }
    }

    private fun bindWakeVerify(view: View) {
        view.findViewById<TextView>(R.id.onb_verify_back)
            .setOnClickListener { show(Step.WAKE_TRAIN) }
        view.findViewById<Button>(R.id.onb_verify_continue).setOnClickListener {
            show(OnboardingFlow.afterWakeVerify())
        }
        view.findViewById<Button>(R.id.onb_verify_skip).setOnClickListener {
            show(OnboardingFlow.afterWakeVerify())
        }
    }

    private fun bindPhoneControl(view: View) {
        view.findViewById<TextView>(R.id.onb_phone_back)
            .setOnClickListener { show(Step.WAKE_VERIFY) }
        view.findViewById<Button>(R.id.onb_phone_open).setOnClickListener {
            // The prototype's mic notice pattern: the system panel does the granting, and the
            // flow advances on return when this device reports the service as enabled.
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure {
                    statusMessage("could not open accessibility settings: ${it.message.orEmpty()}")
                }
        }
        view.findViewById<Button>(R.id.onb_phone_continue).setOnClickListener {
            show(OnboardingFlow.afterPhoneControl())
        }
        if (phoneControlEnabled()) {
            view.findViewById<TextView>(R.id.onb_phone_status)
                .setText(R.string.onb_phone_already_on)
        }
    }

    /**
     * True while [PhoneUseService] is switched on. The setting stores the component list in
     * different spellings across builds, so both full and short forms are checked.
     */
    private fun phoneControlEnabled(): Boolean {
        val component = ComponentName(this, PhoneUseService::class.java)
        val wanted = setOf(component.flattenToString(), component.flattenToShortString())
        val services = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty()
        return services.split(':', ',', '\n')
            .map { it.trim() }
            .any { it in wanted }
    }

    private fun bindDone(view: View) {
        view.findViewById<TextView>(R.id.onb_done_back)
            .setOnClickListener { show(Step.WAKE_TRAIN) }
        view.findViewById<Button>(R.id.onb_done_settings).setOnClickListener {
            openedAssistantSettings = true
            if (!AssistSetup.openAssistantSettings(this)) {
                statusMessage(getString(R.string.onb_open_settings_failed))
            }
        }
        view.findViewById<Button>(R.id.onb_done_finish).setOnClickListener { completeAndExit() }
    }

    // ------------------------------------------------------------- provider checks

    // ------------------------------------------------------------- LLM configuration

    private fun configureLlmOnly(view: View) {
        val type = view.findViewById<Spinner>(R.id.onb_llm_type)
            ?.selectedItemPosition ?: TYPE_OPENAI_LIKE
        val url = view.findViewById<EditText>(R.id.onb_llm_url)
            .text?.toString()?.trim().orEmpty()
        val model = view.findViewById<EditText>(R.id.onb_llm_model)
            .text?.toString()?.trim().orEmpty()
        val key = view.findViewById<EditText>(R.id.onb_llm_key)
            .text?.toString()?.trim().orEmpty()
        val error = view.findViewById<TextView>(R.id.onb_llm_error)
        val continueButton = view.findViewById<Button>(R.id.onb_llm_continue)

        // Persisted through the existing settings store. A blank key selects the only keyless
        // provider, which keeps typed Ollama addresses workable; a key selects the matching
        // preset, or the OpenAI-shaped one for anything else. Anthropic has no runtime provider
        // yet, so its choice is stored as a custom address on the OpenAI-shaped provider — the
        // probe below still checks the combination before anything is saved.
        val providerId = when {
            type == TYPE_ANTHROPIC -> LlmProvider.OPENAI.id
            key.isBlank() -> LlmProvider.OLLAMA_LOCAL.id
            else -> LlmProvider.entries
                .firstOrNull { it.defaultBaseUrl.equals(url, ignoreCase = true) }
                ?.id
                ?: LlmProvider.OPENAI.id
        }

        when (val config = LlmConfig.resolve(providerId, url, model, key)) {
            is LlmConfig.Disabled -> {
                error.text = config.reason
                error.isVisible = true
                continueButton.setText(R.string.onb_retry)
            }

            is LlmConfig.Ready -> {
                checkJob?.cancel()
                view.findViewById<ProgressBar>(R.id.onb_llm_wait).isVisible = true
                continueButton.isEnabled = false
                continueButton.alpha = 0.45f

                checkJob = lifecycleScope.launch {
                    val outcome = probeLlm(config)
                    view.findViewById<ProgressBar>(R.id.onb_llm_wait).isVisible = false
                    continueButton.isEnabled = true
                    continueButton.alpha = 1f
                    outcome.fold(
                        onSuccess = {
                            val application = application as LaciaApplication
                            application.llmSettings.save(LlmSettings(providerId, url, model, key))
                            OnboardingStore(this@OnboardingActivity).providerMode =
                                OnboardingStore.MODE_LLM_ONLY
                            application.llm.refresh()
                            show(OnboardingFlow.afterSetup())
                        },
                        onFailure = {
                            error.setText(R.string.onb_failed)
                            error.isVisible = true
                            continueButton.setText(R.string.onb_retry)
                        },
                    )
                }
            }
        }
    }

    /** A one-word request against the typed endpoint — the settings screen's test, shortened. */
    private suspend fun probeLlm(config: LlmConfig.Ready): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            OpenAiCompatibleClient(
                baseUrl = config.baseUrl,
                apiKey = config.apiKey,
                model = config.model,
                timeoutMs = PROBE_TIMEOUT_MS,
            ).stream(
                LlmRequest(
                    system = "Reply with exactly one word.",
                    messages = listOf(ChatMessage.user("Say OK")),
                ),
            )
                .toList()
                .filterIsInstance<LlmDelta.Text>()
                .joinToString("") { it.value }
        }
    }

    /** "No LLM": blank model and key resolve the runtime to off, with its own reason line. */
    private fun configureNoLlm() {
        val application = application as LaciaApplication
        val settings = application.llmSettings.load()
        application.llmSettings.save(
            LlmSettings(
                providerId = settings.providerId,
                baseUrl = "",
                model = "",
                apiKey = "",
            ),
        )
        // Note this wipes the typed model configuration — the first-run flow has no prior to
        // keep, whereas settings' no-LLM apply deliberately keeps the typed fields.
        OnboardingStore(this).providerMode = OnboardingStore.MODE_NO_LLM
        application.llm.refresh()
    }

    // ------------------------------------------------------------- wake training and verification

    private fun resetTrainingUi() {
        val view = screens[Step.WAKE_TRAIN] ?: return
        view.findViewById<TextView>(R.id.onb_train_title).text =
            getString(R.string.onb_train_title, ATTEMPTS)
        listOf(R.id.onb_train_dot1, R.id.onb_train_dot2, R.id.onb_train_dot3).forEach { id ->
            view.findViewById<TextView>(id).setText(PENDING_DOTS)
        }
        view.findViewById<TextView>(R.id.onb_train_status).text = ""
        view.findViewById<OnboardingWaveform>(R.id.onb_train_wave).active = false
        setEnabledLooks(view.findViewById(R.id.onb_train_continue), false)
    }

    private fun resetVerifyUi() {
        val view = screens[Step.WAKE_VERIFY] ?: return
        view.findViewById<TextView>(R.id.onb_verify_dot).setText(PENDING_DOTS)
        view.findViewById<OnboardingWaveform>(R.id.onb_verify_wave).active = false
        view.findViewById<TextView>(R.id.onb_verify_status).text =
            getString(R.string.onb_verify_hint, WakeWordSettings(this).phraseForDisplay())
        setEnabledLooks(view.findViewById(R.id.onb_verify_continue), false)
    }

    /**
     * Three repeats of the phrase, each attempt one row of dots that turns to OK.
     *
     * The custom route records once per attempt, and the attempt only counts when what the
     * recogniser heard matches the phrase the user configured — heard-but-different is reported
     * and retried. The built-in route asks the trained detector itself, which cannot fire on
     * anything but "Lacia", so the user verifies the phrase their phone will actually listen
     * for.
     */
    private fun startTraining() {
        listenJob?.cancel()
        listenJob = lifecycleScope.launch {
            val application = application as LaciaApplication
            val wake = WakeWordSettings(this@OnboardingActivity)
            val view = screens[Step.WAKE_TRAIN] ?: return@launch
            val status = view.findViewById<TextView>(R.id.onb_train_status)
            val wave = view.findViewById<OnboardingWaveform>(R.id.onb_train_wave)

            if (!hasMicrophone()) {
                status.setText(R.string.wake_needs_microphone)
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
                return@launch
            }

            // One capture at a time on this HAL: hand the always-on service's microphone back.
            WakeWordService.stop(this@OnboardingActivity)

            if (wakeRoute == WakeRoute.BUILT_IN) {
                // The built-in choice is authoritative: drop any custom phrase recorded before,
                // so verification below checks what the user selected on this run.
                wake.useBuiltInPhrase()
            } else {
                // A custom phrase runs the 240 MB recogniser; the trained one needs no model.
                status.setText(R.string.wake_enroll_loading)
                application.transcriber.warmUp()
            }
            status.text = getString(
                R.string.onb_train_say,
                if (wakeRoute == WakeRoute.CUSTOM) wakePhraseDraft else wake.phraseForDisplay(),
            )

            val heard = ArrayList<String>()
            for (attempt in 0 until ATTEMPTS) {
                if (!currentCoroutineContext().isActive) return@launch
                wave.active = true
                var attemptSucceeded = false
                while (!attemptSucceeded) {
                    val heardText = withTimeoutOrNull(ATTEMPT_TIMEOUT_MS) {
                        when (wakeRoute) {
                            WakeRoute.BUILT_IN -> if (listenOnce(trainedDetector(wake))) "" else null
                            else -> recordOnceTranscript()
                        }
                    }
                    attemptSucceeded = when {
                        // Nothing came through at all in the attempt window.
                        heardText == null -> false
                        // The trained detector only reports the configured phrase.
                        wakeRoute == WakeRoute.BUILT_IN -> true
                        // The prototype's gate: what was heard must match the phrase the user
                        // configured, with the tolerance the wake matcher applies at runtime.
                        else -> PhraseMatcher.matches(
                            heardText,
                            listOf(wakePhraseDraft),
                            PhraseMatcher.toleranceFor(wakePhraseDraft),
                        )
                    }
                    if (attemptSucceeded) heardText?.takeIf { it.isNotEmpty() }?.let { heard.add(it) }
                    if (!attemptSucceeded && currentCoroutineContext().isActive) {
                        status.text = if (heardText == null) {
                            getString(R.string.onb_train_retry_hint)
                        } else {
                            getString(R.string.onb_train_mismatch_hint, heardText)
                        }
                    }
                }
                wave.active = false
                setDot(view, attempt, OK_TEXT)
            }

            if (wakeRoute == WakeRoute.CUSTOM) wake.useCustomPhrase(heard)
            status.setText(R.string.onb_train_done_hint)
            setEnabledLooks(view.findViewById(R.id.onb_train_continue), true)
        }
    }

    /** One utterance through the trained detector; true when it is recognised. */
    private suspend fun listenOnce(detector: TrainedHotwordDetector): Boolean {
        try {
            detector.attach(AudioCapture().blocks()).first()
            return true
        } finally {
            detector.release()
        }
    }

    private fun trainedDetector(wake: WakeWordSettings): TrainedHotwordDetector =
        TrainedHotwordDetector(
            context = this,
            vad = AdaptiveVad(),
            threshold = wake.threshold,
        )

    /**
     * Records one utterance and returns what the recogniser heard, or null when nothing came
     * through; the training loop decides per attempt whether the transcript matches the phrase
     * the user configured.
     */
    private suspend fun recordOnceTranscript(): String? {
        val files = WakeSampleRecorder(this).record(1) { _, _ -> }
        val pcm = files.firstOrNull()?.let { WakeSampleRecorder.readPcm(it) } ?: return null
        val text = transcribe(pcm)
        return text.ifEmpty { null }
    }

    private suspend fun transcribe(pcm: ShortArray): String {
        val text = StringBuilder()
        runCatching {
            (application as LaciaApplication).transcriber.transcribe(listOf(pcm).asFlow())
                .collect { event ->
                    if (event is AsrEvent.Final) text.append(event.text)
                }
        }
        return text.toString().trim()
    }

    /**
     * The prototype's verification screen: the assistant is listening, and one wake call flips
     * the dots to "received!". The same detector pair the real service would run is used here,
     * in-process, so nothing new is being listened to in this test.
     */
    private fun startVerify() {
        listenJob?.cancel()
        listenJob = lifecycleScope.launch {
            val application = application as LaciaApplication
            val wake = WakeWordSettings(this@OnboardingActivity)
            val view = screens[Step.WAKE_VERIFY] ?: return@launch
            val wave = view.findViewById<OnboardingWaveform>(R.id.onb_verify_wave)
            val status = view.findViewById<TextView>(R.id.onb_verify_status)

            if (!hasMicrophone()) {
                status.setText(R.string.wake_needs_microphone)
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
                return@launch
            }

            wave.active = true
            try {
                val detector = if (wake.usesCustomPhrase) {
                    PhraseGateHotwordDetector(
                        phrases = wake.customPhrases,
                        transcriber = application.transcriber,
                        vad = AdaptiveVad(),
                    )
                } else {
                    trainedDetector(wake)
                }
                try {
                    detector.attach(AudioCapture().blocks()).first()
                } finally {
                    detector.release()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                wave.active = false
                status.text = throwable.message ?: getString(R.string.onb_failed)
                return@launch
            }

            wave.active = false
            view.findViewById<TextView>(R.id.onb_verify_dot).setText(RECEIVED_TEXT)
            status.text = ""
            setEnabledLooks(view.findViewById(R.id.onb_verify_continue), true)
        }
    }

    private fun cancelListening() {
        listenJob?.cancel()
        listenJob = null
        screens[Step.WAKE_TRAIN]?.findViewById<OnboardingWaveform>(R.id.onb_train_wave)
            ?.active = false
        screens[Step.WAKE_VERIFY]?.findViewById<OnboardingWaveform>(R.id.onb_verify_wave)
            ?.active = false
    }

    // ------------------------------------------------------------- completion

    /**
     * Leaves onboarding the way the prototype implies: with a running assistant. The phrase
     * chosen here is what the service listens for from now on.
     */
    private fun completeAndExit() {
        store.completed = true
        // The first open of the home screen owes this device one bootstrap sync (the pairing
        // attempt may still have failed to reach the server).
        dev.lacia.app.settings.PersonaStore(this).pendingBootstrapSync = true
        val wake = WakeWordSettings(this)
        if (wakeRoute == WakeRoute.BUILT_IN) wake.useBuiltInPhrase()
        wake.enabled = true
        WakeWordService.start(this)
        // The launcher routes here on a fresh install; finishing has to land the user on the
        // app's home, not on an empty task. CLEAR_TOP reuses a home that opened onboarding from
        // its own drawer instead of stacking a second copy.
        startActivity(
            Intent(this, HomeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        finish()
    }

    // ------------------------------------------------------------- small helpers

    private fun setDot(view: View?, attempt: Int, text: String) {
        val dotId = when (attempt) {
            0 -> R.id.onb_train_dot1
            1 -> R.id.onb_train_dot2
            else -> R.id.onb_train_dot3
        }
        view?.findViewById<TextView>(dotId)?.text = text
    }

    private fun statusMessage(message: String) {
        val (screen, statusId) = when (step) {
            Step.WAKE_TRAIN -> Step.WAKE_TRAIN to R.id.onb_train_status
            Step.WAKE_VERIFY -> Step.WAKE_VERIFY to R.id.onb_verify_status
            Step.PHONE_CONTROL -> Step.PHONE_CONTROL to R.id.onb_phone_status
            else -> return
        }
        screens[screen]?.findViewById<TextView>(statusId)?.text = message
    }

    private fun hasMicrophone(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun setEnabledLooks(button: Button, enabled: Boolean) {
        button.isEnabled = enabled
        button.alpha = if (enabled) 1f else 0.45f
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private companion object {
        const val ATTEMPTS = 3
        const val ATTEMPT_TIMEOUT_MS = 20_000L
        const val TYPE_OPENAI_LIKE = 0
        const val TYPE_ANTHROPIC = 1
        const val ANTHROPIC_PRESET = "https://api.anthropic.com/v1"
        const val PENDING_DOTS = "···"
        const val OK_TEXT = "OK"
        const val RECEIVED_TEXT = "received!"
        const val PROBE_TIMEOUT_MS = 20_000

        /** Debug-build screen jump for previews; see onCreate. */
        const val EXTRA_STEP = "step"

        /**
         * The step to enter after the in-flow language switch; survives the recreate that
         * applies the choice, and is cleared on use. An instance field would not survive it.
         */
        var recreationEntryStep: Step? = null

        val LAYOUTS = mapOf(
            Step.LANGUAGE to R.layout.onboard_language,
            Step.MIC_NOTICE to R.layout.onboard_mic,
            Step.PROVIDER to R.layout.onboard_provider,
            Step.OFFICIAL_LOGIN to R.layout.onboard_official_login,
            Step.SELF_HOSTED_LOGIN to R.layout.onboard_selfhosted_login,
            Step.LLM_ONLY to R.layout.onboard_llm_only,
            Step.NO_LLM to R.layout.onboard_no_llm,
            Step.WAKE_SELECT to R.layout.onboard_wake_select,
            Step.WAKE_CUSTOM to R.layout.onboard_wake_custom,
            Step.WAKE_TRAIN to R.layout.onboard_wake_train,
            Step.WAKE_VERIFY to R.layout.onboard_wake_verify,
            Step.PHONE_CONTROL to R.layout.onboard_phone,
            Step.DONE to R.layout.onboard_done,
        )
    }
}
