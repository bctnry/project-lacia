package dev.lacia.core.router

import dev.lacia.skills.ToolParameter
import dev.lacia.skills.ToolSchema
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The hosted gateway client against a fake gateway (the repo's own [FakeSseServer]):
 * the wire shape it must speak, the failure classes it must map for the loop
 * (IllegalState for status errors, IOException for transport), and the delta shape the
 * loop's accumulator expects.
 */
class HostedLlmClientTest {

    private var fake: FakeSseServer? = null

    @After
    fun stop() {
        fake?.close()
        fake = null
    }

    private fun collect(port: Int, request: LlmRequest): String {
        val parts = StringBuilder()
        runBlocking {
            HostedLlmClient("http://127.0.0.1:$port", "token-1").stream(request).collect { delta ->
                if (delta is LlmDelta.Text) parts.append(delta.value)
            }
        }
        return parts.toString()
    }

    @Test
    fun `a completion crosses as one delta with the full text`() {
        fake = FakeSseServer {
            FakeSseServer.Response(
                contentType = "application/json",
                body = JSONObject().put("content", "{\"action\":\"home\"}").toString(),
            )
        }
        val text = collect(fake!!.port, LlmRequest(system = "s", messages = listOf(ChatMessage.user("p"))))
        assertEquals("{\"action\":\"home\"}", text)
    }

    @Test
    fun `the request shape is system plus prompt plus image with the pair token`() {
        val seen = AtomicHolder()
        fake = FakeSseServer { request ->
            seen.request = request
            FakeSseServer.Response(contentType = "application/json", body = JSONObject().put("content", "ok").toString())
        }
        collect(
            fake!!.port,
            LlmRequest(system = "SYSTEM TEXT", messages = listOf(ChatMessage.user("THE PROMPT", imageJpeg = byteArrayOf(1, 2, 3, 4)))),
        )
        val request = seen.request!!
        assertEquals(POST, request.method)
        assertEquals("/v1/gateway/completions", request.path)
        // FakeSseServer lowercases header keys on the way in.
        assertEquals("Bearer token-1", request.headers["authorization"])
        assertTrue(request.headers.keys.any { it.equals("X-Lacia-Request-Id", ignoreCase = true) })
        val body = JSONObject(request.body)
        assertEquals("SYSTEM TEXT", body.getString("system"))
        assertEquals("THE PROMPT", body.getString("prompt"))
        assertTrue(body.optString("imageBase64").isNotEmpty())
    }

    @Test
    fun `a gateway status error is an IllegalStateException, retry-proof for the loop`() {
        fake = FakeSseServer {
            FakeSseServer.Response(
                status = 502,
                contentType = "application/json",
                body = JSONObject().put("error", JSONObject().put("class", "modelError")).toString(),
            )
        }
        val failure = runCatching {
            collect(fake!!.port, LlmRequest(system = "s", messages = listOf(ChatMessage.user("p"))))
        }.exceptionOrNull()
        assertTrue("expected IllegalStateException, got $failure", failure is IllegalStateException)
    }

    @Test
    fun `transport trouble is an IOException the loop's retry treats as retryable`() {
        // No gateway listens on port 1: the connection is refused.
        val failure = runCatching {
            collect(1, LlmRequest(system = "s", messages = listOf(ChatMessage.user("p"))))
        }.exceptionOrNull()
        assertTrue("expected IOException, got $failure", failure is IOException)
    }

    @Test
    fun `a tool call crosses as the delta the router executes`() {
        fake = FakeSseServer {
            FakeSseServer.Response(
                contentType = "application/json",
                body = JSONObject()
                    .put("content", "")
                    .put(
                        "toolCalls",
                        org.json.JSONArray().put(
                            JSONObject().put("name", "timer").put("arguments", "{\"seconds\":60}"),
                        ),
                    )
                    .toString(),
            )
        }
        val deltas = ArrayList<LlmDelta>()
        runBlocking {
            HostedLlmClient("http://127.0.0.1:${fake!!.port}", "token-1")
                .stream(LlmRequest(system = "s", messages = listOf(ChatMessage.user("set a timer"))))
                .collect { deltas += it }
        }
        assertEquals(1, deltas.size)
        val call = deltas[0] as LlmDelta.ToolCall
        assertEquals("timer", call.name)
        assertEquals(60.0, call.args.number("seconds"))
    }

    @Test
    fun `the request carries the conversation, tool schemas, and sampling knobs`() {
        val seen = AtomicHolder()
        fake = FakeSseServer { request ->
            seen.request = request
            FakeSseServer.Response(contentType = "application/json", body = JSONObject().put("content", "ok").toString())
        }
        collect(
            fake!!.port,
            LlmRequest(
                system = "SYSTEM",
                messages = listOf(
                    ChatMessage.user("first"),
                    ChatMessage.assistant("second"),
                    ChatMessage.user("third", imageJpeg = byteArrayOf(1, 2, 3)),
                ),
                tools = listOf(
                    "time" to ToolSchema(
                        description = "current time",
                        parameters = listOf("zone" to ToolParameter("string", "IANA zone")),
                    ),
                ),
                temperature = 0.0,
                think = true,
            ),
        )
        val body = JSONObject(seen.request!!.body)
        val turns = body.getJSONArray("messages")
        assertEquals(3, turns.length())
        assertEquals("user", turns.getJSONObject(0).getString("role"))
        assertEquals("assistant", turns.getJSONObject(1).getString("role"))
        assertEquals("third", turns.getJSONObject(2).getString("content"))
        assertTrue(turns.getJSONObject(2).optString("imageBase64").isNotEmpty())
        assertEquals("time", body.getJSONArray("tools").getJSONObject(0)
            .getJSONObject("function").getString("name"))
        assertEquals(0.0, body.getDouble("temperature"), 0.0)
        assertTrue(body.getBoolean("think"))
    }

    private class AtomicHolder {
        var request: FakeSseServer.Request? = null
    }

    private companion object {
        const val POST = "POST"
    }
}
