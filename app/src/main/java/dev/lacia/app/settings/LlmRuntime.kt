package dev.lacia.app.settings

import dev.lacia.core.router.LlmClient
import dev.lacia.core.router.LlmConfig
import dev.lacia.core.router.OpenAiCompatibleClient

/**
 * Holds the language model client that the router uses, and rebuilds it when settings change.
 *
 * The router asks for a client on every turn rather than holding one, so saving a new key or
 * model in the settings screen takes effect immediately instead of at the next app start.
 */
class LlmRuntime(private val store: LlmSettingsStore) {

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
