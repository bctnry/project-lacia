package dev.lacia.core.router

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmConfigTest {

    @Test
    fun `ollama local needs no key and defaults to the emulator host alias`() {
        val config = LlmConfig.resolve(
            providerId = "ollama-local",
            baseUrl = "",
            model = "glm-5.3-flash:cloud",
            apiKey = "",
        )

        assertTrue(config is LlmConfig.Ready)
        val ready = config as LlmConfig.Ready
        assertEquals(LlmProvider.OLLAMA_LOCAL, ready.provider)
        assertEquals("http://10.0.2.2:11434/v1", ready.baseUrl)
    }

    @Test
    fun `an explicit base url wins over the preset`() {
        val config = LlmConfig.resolve(
            providerId = "ollama-local",
            baseUrl = "http://192.168.1.20:11434/v1",
            model = "qwen3:4b",
            apiKey = "",
        ) as LlmConfig.Ready

        assertEquals("http://192.168.1.20:11434/v1", config.baseUrl)
    }

    @Test
    fun `ollama cloud requires a key`() {
        val missing = LlmConfig.resolve("ollama-cloud", "", "glm-5.3-flash:cloud", "")
        assertTrue(missing is LlmConfig.Disabled)
        assertTrue((missing as LlmConfig.Disabled).reason.contains("apiKey"))

        val ready = LlmConfig.resolve("ollama-cloud", "", "glm-5.3-flash:cloud", "k")
        assertTrue(ready is LlmConfig.Ready)
        assertEquals("https://ollama.com/v1", (ready as LlmConfig.Ready).baseUrl)
    }

    @Test
    fun `provider ids are case insensitive and unknown ids are reported`() {
        assertTrue(LlmConfig.resolve("OLLAMA-LOCAL", "", "m", "") is LlmConfig.Ready)

        val unknown = LlmConfig.resolve("anthropic", "", "m", "k")
        assertTrue(unknown is LlmConfig.Disabled)
        assertTrue((unknown as LlmConfig.Disabled).reason.contains("anthropic"))
    }

    @Test
    fun `a blank model disables the assistant with a specific reason`() {
        val config = LlmConfig.resolve("openai", "", "  ", "sk-x")
        assertTrue(config is LlmConfig.Disabled)
        assertTrue((config as LlmConfig.Disabled).reason.contains("model"))
    }

    @Test
    fun `model names keep their cloud suffix on the local daemon`() {
        val config = LlmConfig.resolve("ollama-local", "", " deepseek-v4.1-flash:1017-cloud ", "") as LlmConfig.Ready
        assertEquals("deepseek-v4.1-flash:1017-cloud", config.model)
    }

    @Test
    fun `direct cloud strips the daemon-only cloud suffix`() {
        val config = LlmConfig.resolve("ollama-cloud", "", "glm-5.3-flash:cloud", "k") as LlmConfig.Ready
        assertEquals("glm-5.3-flash", config.model)
    }
}
