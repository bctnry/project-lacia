package dev.lacia.core.router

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

    private class AtomicHolder {
        var request: FakeSseServer.Request? = null
    }

    private companion object {
        const val POST = "POST"
    }
}
