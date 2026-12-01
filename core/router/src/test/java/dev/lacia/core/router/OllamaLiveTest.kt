package dev.lacia.core.router

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

/**
 * Talks to a real Ollama daemon on this machine.
 *
 * Skipped unless `LACIA_OLLAMA_TEST=1` is set, because a normal test run must not depend on a
 * service running outside the build. When it is set and a daemon is present with at least one
 * cloud model, this exercises the parts a fake server cannot: Ollama's actual SSE framing, its
 * `reasoning` deltas (which the client deliberately ignores), and a real cloud model answering.
 *
 * Manual run:
 *
 *     LACIA_OLLAMA_TEST=1 ./gradlew --no-daemon :core:router:testDebugUnitTest \
 *         --tests '*OllamaLiveTest*' -i
 *
 * `--no-daemon` matters: an already running Gradle daemon keeps the environment it started with,
 * so without it the variable is silently ignored and the tests report as skipped.
 */
class OllamaLiveTest {

    private val baseUrl = "http://127.0.0.1:11434/v1"

    @Test
    fun `streams text from a cloud model through the local daemon`() = runBlocking {
        assumeTrue("set LACIA_OLLAMA_TEST=1 to run", System.getenv("LACIA_OLLAMA_TEST") == "1")

        val models = fetchModelNames()
        assumeTrue("no reachable Ollama daemon at 127.0.0.1:11434", models.isNotEmpty())

        val cloudModel = models.firstOrNull { it.endsWith(":cloud") }
        assumeTrue("daemon has no :cloud model pulled", cloudModel != null)

        println("using model: $cloudModel")
        val client = OpenAiCompatibleClient(
            baseUrl = baseUrl,
            apiKey = "",
            model = cloudModel!!,
            timeoutMs = 120_000,
        )

        val deltas = client.stream(
            LlmRequest(
                system = "Reply with exactly one word and no explanation.",
                messages = listOf(ChatMessage.user("Say OK")),
            ),
        ).toList()

        val text = deltas.filterIsInstance<LlmDelta.Text>().joinToString("") { it.value }
        println("received ${deltas.size} deltas, text='$text'")
        assertTrue("no deltas at all", deltas.isNotEmpty())
        assertTrue("empty reply from $cloudModel", text.isNotBlank())
    }

    @Test
    fun `reassembles a tool call from a cloud model`() = runBlocking {
        assumeTrue("set LACIA_OLLAMA_TEST=1 to run", System.getenv("LACIA_OLLAMA_TEST") == "1")

        val models = fetchModelNames()
        assumeTrue("no reachable Ollama daemon", models.isNotEmpty())

        // Tool support varies per model; try each cloud model until one emits a call.
        var seen: LlmDelta.ToolCall? = null
        var modelUsed: String? = null
        for (model in models.filter { it.endsWith(":cloud") }) {
            val client = OpenAiCompatibleClient(baseUrl, "", model, timeoutMs = 120_000)
            val deltas = try {
                client.stream(
                    LlmRequest(
                        system = "Call the timer tool. Do not answer in text.",
                        messages = listOf(ChatMessage.user("set a timer for five minutes")),
                        tools = listOf("timer" to TIMER_SCHEMA),
                    ),
                ).toList()
            } catch (throwable: Throwable) {
                null
            } ?: continue

            val call = deltas.filterIsInstance<LlmDelta.ToolCall>().firstOrNull()
            if (call != null) {
                seen = call
                modelUsed = model
                break
            }
        }

        assumeTrue("no cloud model here emitted a tool call", seen != null)
        println("tool call from $modelUsed: ${seen!!.name} ${seen.args}")
        assertEquals("timer", seen.name)
        assertEquals(300_000L, seen.args.durationMs("durationMs"))
    }

    private companion object {
        val TIMER_SCHEMA = dev.lacia.skills.ToolSchema(
            description = "Start a countdown timer.",
            parameters = listOf(
                "durationMs" to dev.lacia.skills.ToolParameter("integer", "length in milliseconds"),
            ),
        )
    }

    private fun fetchModelNames(): List<String> = runCatching {
        val connection = URL("http://127.0.0.1:11434/api/tags").openConnection() as HttpURLConnection
        connection.connectTimeout = 2_000
        connection.readTimeout = 3_000
        try {
            if (connection.responseCode != 200) return@runCatching emptyList()
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            Regex("\"name\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList()
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(emptyList())
}
