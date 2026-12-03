package dev.lacia.app

import android.content.Context
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.lacia.app.settings.LlmSettings
import dev.lacia.app.LaciaLocale
import dev.lacia.app.settings.LlmSettingsStore
import dev.lacia.core.router.ChatMessage
import dev.lacia.core.router.LlmConfig
import dev.lacia.core.router.LlmDelta
import dev.lacia.core.router.LlmProvider
import dev.lacia.core.router.LlmRequest
import dev.lacia.core.router.OpenAiCompatibleClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Language-model settings, edited on the device.
 *
 * Everything here was previously a `local.properties` entry, which meant changing a model or a key
 * required a rebuild and reinstall, and put the key inside the package. Now the key is typed here,
 * stored in the app's private preferences, and used from the next turn.
 *
 * TEST AND SAVE performs a real request with the values currently in the fields and stores them
 * only when the service answers, so a wrong address or key is visible immediately and never
 * becomes the live configuration by accident. "Save without testing" covers the offline case,
 * where the answer to "is this the right address" comes the next time the phone is online.
 */
class SettingsActivity : ComponentActivity() {

    private val store by lazy { LlmSettingsStore(this) }

    private lateinit var providerGroup: RadioGroup
    private lateinit var baseUrlField: EditText
    private lateinit var modelField: EditText
    private lateinit var apiKeyField: EditText
    private lateinit var apiKeyLabel: TextView
    private lateinit var apiKeyNote: TextView
    private lateinit var currentStatus: TextView
    private lateinit var resultView: TextView
    private lateinit var testSaveButton: Button
    private lateinit var saveButton: Button

    private var testJob: Job? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LaciaLocale.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        providerGroup = findViewById(R.id.provider_group)
        baseUrlField = findViewById(R.id.base_url)
        modelField = findViewById(R.id.model)
        apiKeyField = findViewById(R.id.api_key)
        apiKeyLabel = findViewById(R.id.api_key_label)
        apiKeyNote = findViewById(R.id.api_key_note)
        currentStatus = findViewById(R.id.current_status)
        resultView = findViewById(R.id.result)
        testSaveButton = findViewById(R.id.test_save)
        saveButton = findViewById(R.id.save)

        apiKeyField.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD

        bindLoadedSettings()

        providerGroup.setOnCheckedChangeListener { _, _ -> onProviderChanged() }

        findViewById<TextView>(R.id.llm_back).setOnClickListener { finish() }
        testSaveButton.setOnClickListener { testAndSave() }
        saveButton.setOnClickListener { saveUntested() }
        findViewById<View>(R.id.reset).setOnClickListener {
            store.clear()
            (application as LaciaApplication).llm.refresh()
            bindLoadedSettings()
            show(getString(R.string.settings2_reset_done))
        }
    }

    override fun onDestroy() {
        testJob?.cancel()
        super.onDestroy()
    }

    private fun bindLoadedSettings() {
        val settings = store.load()

        val provider = LlmProvider.fromId(settings.providerId) ?: LlmProvider.OLLAMA_CLOUD
        providerGroup.check(
            when (provider) {
                LlmProvider.OPENAI -> R.id.provider_openai
                LlmProvider.OLLAMA_LOCAL -> R.id.provider_ollama_local
                LlmProvider.OLLAMA_CLOUD -> R.id.provider_ollama_cloud
            },
        )

        baseUrlField.setText(settings.baseUrl)
        baseUrlField.hint = provider.defaultBaseUrl
        modelField.setText(settings.model)
        apiKeyField.setText(settings.apiKey)

        refreshStatusCard()
        // The listener is attached after this on first load, and check() fires nothing on a
        // rebuild-after-reset, so the key field's state is applied here in both paths.
        onProviderChanged()
    }

    /** The chosen provider decides the preset hint and whether the key field means anything. */
    private fun onProviderChanged() {
        val provider = selectedProvider()
        baseUrlField.hint = provider.defaultBaseUrl
        val needsKey = provider.needsApiKey
        apiKeyField.isEnabled = needsKey
        apiKeyField.alpha = if (needsKey) 1.0f else 0.45f
        // The label stays the same in both cases; the note below states when the field is inert.
        apiKeyLabel.text = getString(R.string.settings_api_key)
        apiKeyNote.isVisible = !needsKey
    }

    private fun selectedProvider(): LlmProvider = when (providerGroup.checkedRadioButtonId) {
        R.id.provider_openai -> LlmProvider.OPENAI
        R.id.provider_ollama_local -> LlmProvider.OLLAMA_LOCAL
        else -> LlmProvider.OLLAMA_CLOUD
    }

    private fun currentSettings(): LlmSettings = LlmSettings(
        providerId = selectedProvider().id,
        baseUrl = baseUrlField.text?.toString()?.trim().orEmpty(),
        model = modelField.text?.toString()?.trim().orEmpty(),
        apiKey = apiKeyField.text?.toString()?.trim().orEmpty(),
    )

    private fun resolve(): LlmConfig = with(currentSettings()) {
        LlmConfig.resolve(providerId, baseUrl, model, apiKey)
    }

    private fun saveUntested() {
        when (val config = resolve()) {
            is LlmConfig.Disabled -> show(getString(R.string.settings2_cannot_test, config.reason))
            is LlmConfig.Ready -> {
                store.save(currentSettings())
                (application as LaciaApplication).llm.refresh()
                refreshStatusCard()
                show(getString(R.string.settings2_untested_saved))
            }
        }
    }

    private fun testAndSave() {
        val config = resolve()
        if (config is LlmConfig.Disabled) {
            show(getString(R.string.settings2_cannot_test, config.reason))
            return
        }
        config as LlmConfig.Ready

        testJob?.cancel()
        setActionsEnabled(false)
        show(getString(R.string.settings2_saving))
        testJob = lifecycleScope.launch {
            val outcome = probe(config)
            setActionsEnabled(true)
            outcome.fold(
                onSuccess = { text ->
                    if (text.isBlank()) {
                        // Reachable but silent counts as a failure to answer, and so saves nothing.
                        show(getString(R.string.settings2_test_empty))
                        return@fold
                    }
                    store.save(currentSettings())
                    (application as LaciaApplication).llm.refresh()
                    refreshStatusCard()
                    show(getString(R.string.settings2_test_ok, text))
                },
                onFailure = { throwable ->
                    show(getString(R.string.settings2_test_failed, throwable.message.orEmpty()))
                },
            )
        }
    }

    /** A one-word request against exactly the typed endpoint, on a worker thread. */
    private suspend fun probe(config: LlmConfig.Ready): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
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
            ).toList()
                .filterIsInstance<LlmDelta.Text>()
                .joinToString("") { it.value }
        }
    }

    private fun setActionsEnabled(enabled: Boolean) {
        testSaveButton.isEnabled = enabled
        saveButton.isEnabled = enabled
        testSaveButton.alpha = if (enabled) 1.0f else 0.45f
        saveButton.alpha = if (enabled) 1.0f else 0.45f
    }

    private fun refreshStatusCard() {
        currentStatus.text = (application as LaciaApplication).llm.status
    }

    private fun show(message: String) {
        resultView.text = message
        resultView.isVisible = true
    }
}
