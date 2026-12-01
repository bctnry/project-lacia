package dev.lacia.core.router

/**
 * Where the language model lives, and what it needs to be reached.
 *
 * The HTTP shape is the same for all three: OpenAI's `/chat/completions` with `stream: true`.
 * Ollama implements that endpoint, both in its local daemon and at `ollama.com`, so the client
 * does not branch on the provider. What differs is the address, and whether an API key is
 * required — which is exactly what this file decides.
 *
 * Ollama's cloud models are ordinary model names ending in `:cloud`, for example
 * `glm-5.3-flash:cloud`. The local daemon proxies them to ollama.com using the account that ran
 * `ollama signin`, so a phone on the same network can use cloud models without holding a key.
 * Pointing the app straight at `ollama.com` skips the daemon and therefore needs the key.
 */
enum class LlmProvider(
    val id: String,
    val defaultBaseUrl: String,
    val needsApiKey: Boolean,
) {
    /** Direct to OpenAI. */
    OPENAI("openai", "https://api.openai.com/v1", needsApiKey = true),

    /**
     * An Ollama daemon on the local network. `10.0.2.2` is the address an emulator uses to reach
     * its host; on a physical phone this must be overridden with the host's LAN address, for
     * example `http://192.168.1.20:11434/v1`.
     */
    OLLAMA_LOCAL("ollama-local", "http://10.0.2.2:11434/v1", needsApiKey = false),

    /** Ollama's hosted endpoint, no local daemon involved. Requires an ollama.com API key. */
    OLLAMA_CLOUD("ollama-cloud", "https://ollama.com/v1", needsApiKey = true),
    ;

    companion object {
        fun fromId(id: String): LlmProvider? =
            entries.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }
    }
}

/**
 * The resolved settings, or a reason why the assistant runs without a language model.
 *
 * Resolution is a pure function so it can be tested without a device, and so the debug screen can
 * tell the user *why* it is off rather than showing a bare "off".
 */
sealed interface LlmConfig {

    data class Ready(
        val provider: LlmProvider,
        val baseUrl: String,
        val model: String,
        val apiKey: String,
    ) : LlmConfig

    data class Disabled(val reason: String) : LlmConfig

    companion object {
        fun resolve(
            providerId: String,
            baseUrl: String,
            model: String,
            apiKey: String,
        ): LlmConfig {
            val provider = LlmProvider.fromId(providerId)
                ?: return Disabled("unknown provider '$providerId'")

            if (model.isBlank()) {
                return Disabled("no model configured (lacia.llm.model)")
            }
            if (provider.needsApiKey && apiKey.isBlank()) {
                return Disabled("${provider.id} needs lacia.llm.apiKey")
            }

            // The local daemon marks cloud models with a ":cloud" suffix; ollama.com's own
            // model ids omit it ("glm-5.3-flash", not "glm-5.3-flash:cloud"). Copying a model name
            // from `ollama list` into the direct preset would otherwise 404.
            val resolvedModel = model.trim().let { name ->
                if (provider == LlmProvider.OLLAMA_CLOUD && name.endsWith(":cloud")) {
                    name.removeSuffix(":cloud")
                } else {
                    name
                }
            }

            return Ready(
                provider = provider,
                baseUrl = baseUrl.ifBlank { provider.defaultBaseUrl },
                model = resolvedModel,
                apiKey = apiKey,
            )
        }
    }
}
