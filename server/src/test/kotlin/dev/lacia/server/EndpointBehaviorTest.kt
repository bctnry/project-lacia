package dev.lacia.server

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * The endpoint behaviours the fixture set does not carry: auth, request validation,
 * method handling, and the modelError parity case without an image.
 */
class EndpointBehaviorTest {

    private val client = HttpClient.newHttpClient()
    private lateinit var server: com.sun.net.httpserver.HttpServer
    private lateinit var base: String

    private fun startEngine(engine: DecideEngine) {
        server = DecideServer(port = 0, token = "test-token", engine = engine).start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun stop() {
        if (::server.isInitialized) server.stop(0)
    }

    @Test
    fun `requests without the device token read nothing`() {
        startEngine(ModelDecideEngine(StubModelClient("{\"action\":\"home\"}")))
        val response = post(body = validRequest().toString(), token = "wrong-token")
        assertEquals(401, response.statusCode())
        assertEquals("auth", response.errorClass())
    }

    @Test
    fun `a malformed body is an invalidRequest`() {
        startEngine(ModelDecideEngine(StubModelClient("{\"action\":\"home\"}")))
        val response = post(body = "not json", token = "test-token")
        assertEquals(400, response.statusCode())
        assertEquals("invalidRequest", response.errorClass())
    }

    @Test
    fun `a request without a goal is an invalidRequest`() {
        startEngine(ModelDecideEngine(StubModelClient("{\"action\":\"home\"}")))
        val bad = validRequest().remove("goal")
        val response = post(body = bad.toString(), token = "test-token")
        assertEquals(400, response.statusCode())
        assertEquals("invalidRequest", response.errorClass())
    }

    @Test
    fun `an unknown protocol is an invalidRequest`() {        startEngine(ModelDecideEngine(StubModelClient("{\"action\":\"home\"}")))
        val bad = validRequest().put("protocol", 2)
        val response = post(body = bad.toString(), token = "test-token")
        assertEquals(400, response.statusCode())
        assertEquals("invalidRequest", response.errorClass())
    }

    @Test
    fun `a model status error without an image is not an outage of the vision path`() {
        startEngine(ModelDecideEngine(ThrowingModelClientWrapper(ModelHttpError(401, "bad key"))))
        val response = post(body = validRequest(screenshot = null).toString(), token = "test-token")
        assertEquals(502, response.statusCode())
        val error = JSONObject(response.body()).getJSONObject("error")
        assertEquals("modelError", error.getString("class"))
        assertEquals(false, error.getBoolean("hadImage"))
    }

    @Test
    fun `a model status error with an image flips the vision path`() {
        startEngine(ModelDecideEngine(ThrowingModelClientWrapper(ModelHttpError(422, "refused"))))
        val response = post(body = validRequest(screenshot = "aGVsbG8=").toString(), token = "test-token")
        assertEquals(502, response.statusCode())
        val error = JSONObject(response.body()).getJSONObject("error")
        assertEquals("modelError", error.getString("class"))
        assertEquals(true, error.getBoolean("hadImage"))
    }

    @Test
    fun `get is not the decide method`() {
        startEngine(ModelDecideEngine(StubModelClient("{\"action\":\"home\"}")))
        val response = client.send(
            HttpRequest.newBuilder()
                .uri(URI.create("$base/v1/agent/decide"))
                .header("Authorization", "Bearer test-token")
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(405, response.statusCode())
        assertEquals("invalidRequest", response.errorClass())
    }

    private fun validRequest(screenshot: String? = null): JSONObject = JSONObject()
        .put("protocol", 1)
        .put("requestId", "beh-001")
        .put("goal", "Open VLC and create a playlist called Late Night")
        .put("originalUtterance", "帮我在 VLC 建一个叫 Late Night 的播放列表")
        .put("today", "Tuesday, December 1, 2026")
        .put("step", 0)
        .put("screen", "app=dev.lacia.app\n[1] TextView \"Talk\" center=(540,2000)")
        .putOpt("screenshotJpeg", screenshot)
        .put("history", JSONArray())
        .put("notes", "")
        .put("unchanged", false)

    private fun post(body: String, token: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder()
            .uri(URI.create("$base/v1/agent/decide"))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun HttpResponse<String>.errorClass(): String {
        val error = JSONObject(body()).getJSONObject("error")
        assertTrue(error.has("class"))
        return error.getString("class")
    }

    private class StubModelClient(private val reply: String) : ModelClient {
        override fun complete(system: String, prompt: String, imageBase64: String?): String = reply
    }

    private class ThrowingModelClientWrapper(private val failure: RuntimeException) : ModelClient {
        override fun complete(system: String, prompt: String, imageBase64: String?): String {
            throw failure
        }
    }
}
