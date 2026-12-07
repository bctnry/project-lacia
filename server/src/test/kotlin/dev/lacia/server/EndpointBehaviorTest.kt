package dev.lacia.server

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * The endpoint behaviours the fixture set does not carry: auth, request validation,
 * method handling, and the modelError parity case without an image.
 */
class EndpointBehaviorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val client = HttpClient.newHttpClient()
    private lateinit var server: com.sun.net.httpserver.HttpServer
    private lateinit var base: String

    private fun startEngine(engine: DecideEngine) {
        server = DecideServer(
            port = 0,
            token = "test-token",
            engine = engine,
            episodeLogger = EpisodeLogger(tmp.root.toPath()),
        ).start()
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
    fun `a request without a goal is an invalidRequest and stays unlogged`() {
        startEngine(ModelDecideEngine(StubModelClient("{\"action\":\"home\"}")))
        val bad = validRequest().remove("goal")
        val response = post(body = bad.toString(), token = "test-token")
        assertEquals(400, response.statusCode())
        assertEquals("invalidRequest", response.errorClass())
        assertEquals(0, tmp.root.listFiles()!!.size)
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
        val response = post(body = validRequest(screenshot = null, requestId = "beh-image-no").toString(), token = "test-token")
        assertEquals(502, response.statusCode())
        val error = JSONObject(response.body()).getJSONObject("error")
        assertEquals("modelError", error.getString("class"))
        assertEquals(false, error.getBoolean("hadImage"))
        assertRecorded("beh-image-no", outcome = "modelError")
    }

    @Test
    fun `a model status error with an image flips the vision path`() {
        startEngine(ModelDecideEngine(ThrowingModelClientWrapper(ModelHttpError(422, "refused"))))
        val response = post(body = validRequest(screenshot = "aGVsbG8=", requestId = "beh-image-yes").toString(), token = "test-token")
        assertEquals(502, response.statusCode())
        val error = JSONObject(response.body()).getJSONObject("error")
        assertEquals("modelError", error.getString("class"))
        assertEquals(true, error.getBoolean("hadImage"))
        assertRecorded("beh-image-yes", outcome = "modelError")
    }

    @Test
    fun `the console and the administration page are separate, served static documents`() {
        startEngine(ModelDecideEngine(StubModelClient("{\"action\":\"home\"}")))
        // Direct app root points at the console; the public site owns "/" at the proxy.
        val root = TestHttp.get(server.address.port, "/")
        assertEquals(302, root.statusCode())
        assertEquals("/console", root.headers().firstValue("Location").orElse(""))

        val console = TestHttp.get(server.address.port, "/console")
        assertEquals(200, console.statusCode())
        assertTrue(console.body().contains("console"))
        assertTrue(console.body().contains("/console/console.js"))

        val admin = TestHttp.get(server.address.port, "/admin")
        assertEquals(200, admin.statusCode())
        assertTrue(admin.body().contains("administration"))
        assertTrue(admin.body().contains("/admin/admin.js"))
        // Every admin write must be able to report back, and the page must be able to
        // re-read the store: the controls that were silent in the first split.
        assertTrue(admin.body().contains("Reload from server"))
        assertTrue(admin.body().contains("role=\"status\""))
        // The Server tab is where the deployment-wide model and tiers are edited.
        assertTrue(admin.body().contains("Server default model"))
        assertTrue(admin.body().contains("Tiers"))

        val confirm = TestHttp.get(server.address.port, "/confirm")
        assertEquals(200, confirm.statusCode())
        assertTrue(confirm.body().contains("/v1/dashboard/confirm-email"))

        assertEquals(200, TestHttp.get(server.address.port, "/console/console.js").statusCode())
        assertEquals(200, TestHttp.get(server.address.port, "/console/styles.css").statusCode())
        assertEquals(200, TestHttp.get(server.address.port, "/admin/admin.js").statusCode())
        assertEquals(200, TestHttp.get(server.address.port, "/admin/styles.css").statusCode())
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

    private fun validRequest(screenshot: String? = null, requestId: String = "beh-001"): JSONObject = JSONObject()
        .put("protocol", 1)
        .put("requestId", requestId)
        .put("episodeId", requestId)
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

    /** The step record for [requestId] exists, exactly once, with the expected outcome. */
    private fun assertRecorded(requestId: String, outcome: String) {
        val steps = EpisodeLogger(tmp.root.toPath()).episodeSteps(requestId)
        assertEquals(1, steps.size)
        assertEquals(outcome, JSONObject(steps[0].toFile().readText()).getString("outcome"))
    }

    private class StubModelClient(private val reply: String) : ModelClient {
        override fun complete(system: String, prompt: String, imageBase64: String?): ModelReply =
            ModelReply(content = reply, promptTokens = 11, completionTokens = 7)
    }

    private class ThrowingModelClientWrapper(private val failure: RuntimeException) : ModelClient {
        override fun complete(system: String, prompt: String, imageBase64: String?): ModelReply {
            throw failure
        }
    }
}
