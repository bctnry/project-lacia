package dev.lacia.core.router

import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * The full account chain of SERVER_API_DOC.md §1 against a *real* server process — signup →
 * self-issued pairing code → pair → a sealed decide call whose envelope the server answers —
 * because the pairing and envelope code is exactly the layer a hand-written test server would
 * faithfully get wrong. Skipped where the server binary is absent (CI without the worktree).
 *
 * The binary is the hosted-loop worktree's install output
 * (`server/build/install/server/bin/server`); point it at `lacia.clientTest.serverBinary` if it
 * lives somewhere else. No model key is configured for the test account, so the decide call
 * is expected to end in `503 modelConfigMissing` — after the envelope and the auth have been
 * accepted, which is precisely what this suite pins down.
 */
class HostedServerLiveTest {

    private fun serverBinary(): File? = sequenceOf(
        System.getProperty("lacia.clientTest.serverBinary"),
        "../server/build/install/server/bin/server",
        "../server/build/install/server/server",
        "/home/bctnry/workspace/project-lacia-hosted-loop/server/build/install/server/bin/server",
    ).filterNotNull()
        .map(::File)
        .firstOrNull { it.canExecute() }

    @Test
    fun `signup, self-pairing and a sealed decide call against the real server`() {
        val binary = serverBinary() ?: return assumeNoServer()
        val work = createTempDir("lacia-client-test")
        val sqlite = File(work, "accounts.db").absolutePath
        val port = 18000 + (Math.random() * 8000).toInt()

        val process = ProcessBuilder(
            binary.absolutePath,
        ).apply {
            environment()["LACIA_SERVER_PORT"] = port.toString()
            environment()["LACIA_DB_PATH"] = sqlite
            environment()["LACIA_SERVER_TOKEN"] = "seed-${UUID.randomUUID()}"
            environment()["LACIA_BIND"] = "127.0.0.1"
            // The server refuses to start without a model stanza; an unreachable one is fine —
            // the decide path answers its transport class after the envelope and auth pass.
            environment()["LACIA_MODEL_BASE_URL"] = "http://127.0.0.1:1/v1"
            environment()["LACIA_MODEL_MODEL"] = "test-model"
            redirectErrorStream(true)
            redirectOutput(File(work, "server.log"))
        }.start()

        val server = HostedServer("http://127.0.0.1:$port", timeoutMs = 10_000)
        try {
            waitUntilHealthy(server)

            // §6: sign-up is self-service here (default open) and answers with a session.
            val session = server.signup("lacia-client-test@example.com", "a-long-password")
            assertEquals("lacia-client-test@example.com", session.email)

            // The pairing code the account session issues to itself (§1, dashboard path).
            val code = server.issuePairingCode(session.sessionCookie)
            assertTrue(code.length == 8)

            // §1: the phone pairs, generating its Layer B keypair on-device.
            val (layerBPrivate, layerBPublic) = X25519Math.newKeyPair()
            val grant = server.pair(code, deviceName = "client-test", layerBPublicBase64Url = X25519Math.base64Url(layerBPublic))
            assertTrue(grant.deviceToken.isNotBlank())
            assertTrue(grant.layerAPublicRaw != null && grant.layerAPublicRaw.size == 32)

            // §2: a decide call with the paired token under a Layer A envelope. This test
            // server has no model credential configured, so the decision ends in the
            // engine's transport class (`modelUnreachable`) — reaching it proves the
            // envelope unwrapped and the token authorized (400 invalidRequest or 401 auth
            // would fire first, exactly the bugs this call is watching for).
            val client = AgentDecideClient(
                "http://127.0.0.1:$port",
                grant.deviceToken,
                grant.layerAPublicRaw,
            )
            val payload = org.json.JSONObject()
                .put("goal", "Open a settings panel")
                .put("today", "Friday, December 4, 2026")
                .put("step", 0)
                .put("screen", "app=com.android.settings\n[1] TextView Settings")
                .put("screenshotJpeg", JSONObject.NULL)
                .put("history", emptyList<String>())
                .put("notes", "")
                .put("unchanged", false)
            try {
                client.decide(UUID.randomUUID().toString(), null, payload)
                error("a decide without a model credential must not answer 200")
            } catch (expected: AgentDecideClient.Decision.Failure) {
                assertTrue(
                    "the sealed call should have reached the decision engine, not auth: $expected",
                    expected is AgentDecideClient.Decision.Failure.ConnectionLost,
                )
            }

            // The same call, unsealed: a plain client rides on TLS alone, and the server
            // answers with the same typed class — the plain path is still intact.
            val plain = AgentDecideClient("http://127.0.0.1:$port", grant.deviceToken)
            try {
                plain.decide(UUID.randomUUID().toString(), null, payload)
                error("a decide without a model credential must not answer 200")
            } catch (expected: AgentDecideClient.Decision.Failure) {
                assertTrue(expected is AgentDecideClient.Decision.Failure.ConnectionLost)
            }

            // The gateway (the doc's zero-refactor path), also sealed: HostedLlmClient maps
            // the server's typed failure into the loop's status-error class, and the 502 in
            // its message is the proof that the sealed call was accepted all the way to the
            // model stage (a bad envelope would have been 400 invalidRequest instead).
            val gateway = HostedLlmClient("http://127.0.0.1:$port", grant.deviceToken, grant.layerAPublicRaw)
            kotlinx.coroutines.test.runTest {
                try {
                    gateway.stream(
                        LlmRequest(
                            system = "Reply with exactly one word.",
                            messages = listOf(ChatMessage.user("Say OK")),
                        ),
                    ).first()
                    error("a gateway call against an unreachable provider must not answer 200")
                } catch (status: IllegalStateException) {
                    assertTrue(
                        "expected the gateway's 502 modelUnreachable, got: ${status.message}",
                        status.message.orEmpty().contains("HTTP 502"),
                    )
                }
            }        } finally {
            process.destroy()
            work.deleteRecursively()
        }
    }

    @Test
    fun `signup-info reflects a closed sign-up switch`() {
        val binary = serverBinary() ?: return assumeNoServer()
        val work = createTempDir("lacia-client-test")
        val port = 18000 + (Math.random() * 8000).toInt()
        val process = ProcessBuilder(binary.absolutePath).apply {
            environment()["LACIA_SERVER_PORT"] = port.toString()
            environment()["LACIA_DB_PATH"] = File(work, "accounts.db").absolutePath
            environment()["LACIA_SERVER_TOKEN"] = "seed-${UUID.randomUUID()}"
            environment()["LACIA_SIGNUP_OPEN"] = "false"
            environment()["LACIA_BIND"] = "127.0.0.1"
            environment()["LACIA_MODEL_BASE_URL"] = "http://127.0.0.1:1/v1"
            environment()["LACIA_MODEL_MODEL"] = "test-model"
            redirectErrorStream(true)
            redirectOutput(File(work, "server.log"))
        }.start()
        val server = HostedServer("http://127.0.0.1:$port", timeoutMs = 10_000)
        try {
            waitUntilHealthy(server)
            val info = server.signupInfo()
            assertFalse(info.signUpOpen)
            assertEquals("free", info.defaultTier)
            assertTrue("bench" in info.tiers)
            try {
                server.signup("nobody@example.com", "a-long-password")
                error("sign-up is closed; this must not succeed")
            } catch (closed: HostedServer.HostedServerException) {
                assertEquals(403, closed.status)
                assertEquals("signupClosed", closed.errorClass)
            }
        } finally {
            process.destroy()
            work.deleteRecursively()
        }
    }

    private fun waitUntilHealthy(server: HostedServer) {
        var connected = false
        var lastFailure: Exception? = null
        for (attempt in 0 until 60) {
            try {
                server.signupInfo()
                connected = true
                break
            } catch (io: java.io.IOException) {
                lastFailure = io
                Thread.sleep(250)
            } catch (typed: HostedServer.HostedServerException) {
                // The server is answering; healthy for these purposes.
                connected = true
                break
            }
        }
        if (!connected) throw IllegalStateException("the test server never came up", lastFailure)
    }

    private fun assumeNoServer() {
        println("HostedServerLiveTest skipped: no server binary present")
    }
}
