package dev.lacia.server

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * The contract test: every fixture in contract/agent-decide/v1/fixtures/ is run through
 * the real endpoint with the model stubbed per the fixture's reply or failure, and the
 * response must equal the expected one (with the policyVersion wildcard "*").
 *
 * This is the same fixture set the client tests will consume; one-sided drift to the
 * contract fails here first (HOSTED_LOOP_PLAN.md §12.3).
 */
class FixturesContractTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val client = HttpClient.newHttpClient()

    @Test
    fun everyFixtureMatchesTheContract() {
        val fixturesDir = locateFixturesDir()
        val files = fixturesDir.listFiles { file -> file.name.endsWith(".json") }!!
            .sortedBy { it.name }
        assertTrue("no fixtures found under $fixturesDir", files.isNotEmpty())
        val logger = EpisodeLogger(tmp.root.toPath())

        for (file in files) {
            val fixture = JSONObject(file.readText())
            val engine = engineFor(fixture)
            val server = DecideServer(
                port = 0,
                token = "test-token",
                engine = engine,
                episodeLogger = logger,
                modelDescription = "stub-model via test",
            ).start()

            try {
                val port = server.address.port
                val request = fixture.getJSONObject("request")
                val response = client.send(
                    HttpRequest.newBuilder()
                        .uri(URI.create("http://127.0.0.1:$port/v1/agent/decide"))
                        .header("Authorization", "Bearer test-token")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(request.toString()))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                )

                val expected = fixture.getJSONObject("expected")
                val message = "fixture ${fixture.optString("name", file.name)}"
                assertEquals(message, expected.getInt("status"), response.statusCode())
                assertJsonEquals(expected.getJSONObject("body"), JSONObject(response.body()), message)

                // The episode log must carry the step verbatim: one file under the request's
                // episode group, with the prompt, the reply, and the outcome as decided.
                val episodeId = request.optString("episodeId").ifBlank { request.optString("requestId") }
                val steps = logger.episodeSteps(episodeId)
                assertEquals("$message: one step logged", 1, steps.size)
                val record = JSONObject(steps[0].toFile().readText())
                val expectedOutcome =
                    if (expected.getInt("status") == 200) "ok"
                    else expected.getJSONObject("body").getJSONObject("error").getString("class")
                assertEquals("$message: outcome", expectedOutcome, record.getString("outcome"))
                // The request echo is verbatim; grouping is computed from it.
                assertEquals("$message: request echo verbatim", request.optString("episodeId"), record.getJSONObject("request").optString("episodeId"))
                assertEquals("$message: grouped under the episode", request.optString("episodeId").ifBlank { request.optString("requestId") }, steps[0].parent.toFile().name)
                assertTrue("$message: prompt recorded verbatim", record.getString("prompt").startsWith("Goal: "))
                if (fixture.has("modelReply")) {
                    assertEquals("$message: reply verbatim", fixture.getString("modelReply"), record.getString("reply"))
                }
            } finally {
                server.stop(0)
            }
        }
    }

    private fun engineFor(fixture: JSONObject): DecideEngine {
        if (fixture.has("modelReply")) {
            return ModelDecideEngine(StubModelClient(reply = fixture.getString("modelReply")))
        }
        return when (fixture.optString("modelFailure")) {
            "modelUnreachable" -> ModelDecideEngine(ThrowingModelClient(ModelTransportError(IllegalStateException("stub"))))
            "modelError" -> ModelDecideEngine(ThrowingModelClient(ModelHttpError(424, "stub")))
            else -> error("fixture carries neither modelReply nor a known modelFailure")
        }
    }

    private class StubModelClient(private val reply: String) : ModelClient {
        override fun complete(system: String, prompt: String, imageBase64: String?): ModelReply =
            ModelReply(content = reply, promptTokens = 11, completionTokens = 7)
    }

    private class ThrowingModelClient(private val failure: RuntimeException) : ModelClient {
        override fun complete(system: String, prompt: String, imageBase64: String?): ModelReply {
            throw failure
        }
    }

    /**
     * Walks up from the working directory until contract/agent-decide/v1/fixtures shows
     * up, whether Gradle ran with the repo root or the server module as the working dir.
     */
    private fun locateFixturesDir(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(6) {
            val candidate = File(dir, "contract/agent-decide/v1/fixtures")
            if (candidate.isDirectory) return candidate
            dir = dir?.parentFile
        }
        error("contract fixtures directory not found from ${System.getProperty("user.dir")}")
    }

    /** Key sets must match exactly; "*" is the wildcard only for policyVersion's string. */
    private fun assertJsonEquals(expected: JSONObject, actual: JSONObject, message: String) {
        assertEquals(message, expected.keySet(), actual.keySet())
        for (key in expected.keySet()) {
            val expectedValue = expected.get(key)
            val actualValue = actual.get(key)
            if (expectedValue is JSONObject) {
                assertTrue(message, actualValue is JSONObject)
                assertJsonEquals(expectedValue, actualValue as JSONObject, message)
            } else if (expectedValue is JSONArray) {
                val actualArray = actualValue as JSONArray
                assertEquals(message, expectedValue.length(), actualArray.length())
                for (index in 0 until expectedValue.length()) {
                    val expectedItem = expectedValue[index]
                    val actualItem = actualArray[index]
                    if (expectedItem is JSONObject) {
                        assertTrue(message, actualItem is JSONObject)
                        assertJsonEquals(expectedItem, actualItem as JSONObject, message)
                    } else {
                        assertEquals(message, expectedItem.toString(), actualItem.toString())
                    }
                }
            } else if (expectedValue == "*" && key == "policyVersion") {
                assertTrue(message, actualValue is String && (actualValue as String).isNotBlank())
            } else {
                assertEquals(message, expectedValue.toString(), actualValue.toString())
            }
        }
    }
}
