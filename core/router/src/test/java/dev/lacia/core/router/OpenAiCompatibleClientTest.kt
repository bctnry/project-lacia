package dev.lacia.core.router

import dev.lacia.skills.ToolParameter
import dev.lacia.skills.ToolSchema
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs the real HTTP client against a fake server on localhost.
 *
 * This is the test that proves something the compiler cannot: that the request shape is what a
 * provider expects, that SSE framing survives keep-alive comments and blank lines, and that
 * tool-call fragments are reassembled into arguments a skill can actually use.
 *
 * No API key, no network, no device.
 */
class OpenAiCompatibleClientTest {

    private lateinit var server: FakeSseServer
    private val lastRequest = AtomicReference("")
    private val lastAuthorization = AtomicReference("")

    @Before
    fun startServer() {
        server = FakeSseServer { request ->
            lastRequest.set(request.body)
            lastAuthorization.set(request.headers["authorization"].orEmpty())
            // The error test points at a path containing "nope"; everything else succeeds.
            if (request.path.contains("nope")) {
                FakeSseServer.Response(status = 404, body = """{"error":"not found"}""")
            } else {
                FakeSseServer.Response(body = bodyToReturn)
            }
        }
    }

    @After
    fun stopServer() {
        server.close()
    }

    /** Set per test; the server only answers once, so this is a plain field rather than a lambda. */
    private var bodyToReturn: String = ""

    private fun client(apiKey: String = "test-key") = OpenAiCompatibleClient(
        baseUrl = "http://127.0.0.1:${server.port}/v1",
        apiKey = apiKey,
        model = "test-model",
    )

    private fun sse(vararg chunks: String): String =
        chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    private fun request(utterance: String, withTools: Boolean = false) = LlmRequest(
        system = "be brief",
        messages = listOf(ChatMessage.user(utterance)),
        tools = if (withTools) listOf("timer" to TIMER_SCHEMA) else emptyList(),
    )

    @Test
    fun `streams text deltas`() = runBlocking {
        bodyToReturn = sse(
            """{"choices":[{"delta":{"content":"It is "}}]}""",
            """{"choices":[{"delta":{"content":"three o'clock"}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
        )

        val deltas = client().stream(request("what time is it")).toList()

        assertEquals(
            listOf("It is ", "three o'clock"),
            deltas.filterIsInstance<LlmDelta.Text>().map { it.value },
        )
    }

    @Test
    fun `ignores keep-alive comments and blank lines`() = runBlocking {
        bodyToReturn = ": keep-alive\n\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n" +
            "\n" +
            "data: [DONE]\n\n"

        val deltas = client().stream(request("hi")).toList()

        assertEquals(listOf("ok"), deltas.filterIsInstance<LlmDelta.Text>().map { it.value })
    }

    @Test
    fun `reassembles a streamed tool call`() = runBlocking {
        bodyToReturn = sse(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"timer","arguments":""}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"durat"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"ionMs\": 300000}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
        )

        val deltas = client().stream(request("set a timer for five minutes")).toList()
        val call = deltas.filterIsInstance<LlmDelta.ToolCall>().single()

        assertEquals("timer", call.name)
        assertEquals(300_000L, call.args.durationMs("durationMs"))
    }

    @Test
    fun `sends the model, the tools and the auth header`() = runBlocking {
        bodyToReturn = sse("""{"choices":[{"delta":{"content":"ok"}}]}""")

        client(apiKey = "secret").stream(request("hi", withTools = true)).toList()

        assertEquals("Bearer secret", lastAuthorization.get())
        val body = lastRequest.get()
        assertTrue("model missing: $body", body.contains("\"model\":\"test-model\""))
        assertTrue("stream flag missing", body.contains("\"stream\":true"))
        assertTrue("tools missing", body.contains("\"tools\""))
        assertTrue("tool name missing", body.contains("\"name\":\"timer\""))
        assertTrue("system prompt missing", body.contains("be brief"))
    }

    @Test
    fun `surfaces http errors instead of hanging`() = runBlocking {
        bodyToReturn = sse("""{"choices":[{"delta":{"content":"unused"}}]}""")

        // A baseUrl that the fake server answers with 404.
        val failing = OpenAiCompatibleClient(
            baseUrl = "http://127.0.0.1:${server.port}/nope",
            apiKey = "k",
            model = "m",
            timeoutMs = 2_000,
        )

        val result = runCatching { failing.stream(request("hi")).toList() }

        assertTrue("expected a failure, got $result", result.isFailure)
    }

    private companion object {
        val TIMER_SCHEMA = ToolSchema(
            description = "Start a timer.",
            parameters = listOf("durationMs" to ToolParameter("integer", "milliseconds")),
        )
    }
}
