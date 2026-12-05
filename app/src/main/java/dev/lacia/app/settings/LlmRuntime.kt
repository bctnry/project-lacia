package dev.lacia.app.settings

import dev.lacia.app.onboarding.OnboardingStore
import dev.lacia.core.router.LlmClient
import dev.lacia.core.router.LlmConfig
import dev.lacia.core.router.OpenAiCompatibleClient

/**
 * Holds the language model client that the router uses, and rebuilds it when settings change.
 *
 * The router asks for a client on every turn rather than holding one, so saving a new key or
 * model in the settings screen takes effect immediately instead of at the next app start.
 *
 * The provider mode chosen in onboarding or settings decides what runs here, because the mode is
 * the answer to "who provides the agent's abilities": `llm-only` runs this file's on-device
 * client; `official` and `self-hosted` mean the paired deployment serves the model, so the
 * on-device model reports itself off with the hosted answer in its status line; `no-llm` is off.
 * The stored model fields survive a hosted or none choice untouched, so switching back to
 * `llm-only` restores what was typed.
 */
class LlmRuntime(
    private val store: LlmSettingsStore,
    private val modeProvider: () -> String? = { null },
    private val hostedServerName: () -> String? = { null },
) {

    @Volatile
    var current: LlmClient? = null
        private set

    /** Human-readable state for the debug screen and the settings screen. */
    @Volatile
    var status: String = "off"
        private set

    init {
        refresh()
    }

    fun refresh() {
        // Decisions made during or after onboarding, or the mode the device's pairing implies.
        when (modeProvider().orEmpty().ifEmpty { OnboardingStore.MODE_LLM_ONLY }) {
            OnboardingStore.MODE_OFFICIAL -> hosted("the official deployment")
            OnboardingStore.MODE_SELF_HOSTED -> hosted("your deployment")
            OnboardingStore.MODE_NO_LLM -> {
                current = null
                status = "off — no language model"
            }

            else -> resolveOnDeviceModel()
        }
    }

    /** Hosted mode: the on-device model is not the provider; the paired server is. */
    private fun hosted(where: String) {
        val server = hostedServerName()
        if (server == null) {
            current = null
            status = "off — not paired to $where yet (pair in settings)"
        } else {
            current = null
            status = "agent abilities via $server"
        }
    }

    private fun resolveOnDeviceModel() {
        val settings = store.load()
        when (
            val config = LlmConfig.resolve(
                providerId = settings.providerId,
                baseUrl = settings.baseUrl,
                model = settings.model,
                apiKey = settings.apiKey,
            )
        ) {
            is LlmConfig.Disabled -> {
                current = null
                status = "off — ${config.reason}"
            }

            is LlmConfig.Ready -> {
                current = OpenAiCompatibleClient(
                    baseUrl = config.baseUrl,
                    apiKey = config.apiKey,
                    model = config.model,
                    // 60 s: the default 20 s read timeout fired mid-task on the phone agent, where
                    // one request carries a screenshot and a long prompt, and a busy host can
                    // need most of a minute to start streaming.
                    timeoutMs = 60_000,
                )
                status = "${config.model} via ${config.provider.id}\n${config.baseUrl}"
            }
        }
    }
}
