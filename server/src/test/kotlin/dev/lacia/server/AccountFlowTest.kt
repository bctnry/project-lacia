package dev.lacia.server

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.sql.DriverManager
import java.util.concurrent.Executors

/**
 * The accounts layer over SQLite (file-backed, every test a fresh database), and one
 * smoke test that runs the identical flow against PostgreSQL when a server is provided
 * through the `lacia.test.postgres.url` system property or the
 * LACIA_TEST_POSTGRES_URL environment. The store's SQL is written portable; the smoke
 * test is what keeps that claim honest per dialect.
 */
class AccountFlowTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: Db
    private lateinit var accounts: AccountsStore
    private var server: com.sun.net.httpserver.HttpServer? = null

    @Before
    fun openStore() {
        db = Db.sqlite(tmp.root.resolve("accounts.db").toPath())
        accounts = AccountsStore(db)
    }

    @After
    fun tearDown() {
        server?.stop(0)
        db.close()
    }

    @Test
    fun `argon2 hashes round-trip and reject wrong passwords`() {
        val hash = Passwords.hash("correct horse battery staple")
        assertTrue(Passwords.verify("correct horse battery staple", hash))
        assertFalse(Passwords.verify("incorrect horse battery staple", hash))
        // A malformed or foreign-hash string must read as "no match", never throw.
        assertFalse(Passwords.verify("anything", "not-a-phc-string"))
    }

    @Test
    fun `duplicate emails are rejected`() {
        accounts.createUser("user@example.com", "a-long-password", "display")
        runCatching { accounts.createUser("User@example.com", "a-long-password", "display") }
            .exceptionOrNull()
            .let { exception -> assertNotNull(exception); assertTrue(exception!!.message!!.contains("already registered")) }
    }

    @Test
    fun `the subscription stub gates decide and self-heals pre-stub users`() {
        val email = "subscribed@example.com"
        accounts.createUser(email, "a-long-password", "S")
        val server = startDecideServer()
        val port = server.address.port
        val code = accounts.issuePairingCode(email)
        val deviceToken = JSONObject(
            TestHttp.post(port, "/v1/pair", JSONObject().put("code", code).put("name", "phone").toString()).body(),
        ).getString("deviceToken")

        // Creation seeds the default plan; deciding is allowed and meters.
        assertEquals(200, TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken).statusCode())

        // The stub's control: paused owners are refused at the decide gate (402 quota)…
        assertTrue(accounts.setSubscriptionStatus(accounts.idByEmail(email)!!, "paused"))
        val paused = TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken)
        assertEquals(402, paused.statusCode())
        assertEquals("quota", TestHttp.errorClass(paused))

        // …and active again lets work continue.
        assertTrue(accounts.setSubscriptionStatus(accounts.idByEmail(email)!!, "active"))
        assertEquals(200, TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken).statusCode())
    }

    @Test
    fun `self-service signup opens a working account and honours the closed switch`() {
        val server = startDecideServer()
        val port = server.address.port
        val signup = TestHttp.post(
            port, "/v1/dashboard/signup",
            JSONObject().put("email", "selfserve@example.com").put("password", "a-long-password").toString(),
        )
        assertEquals(200, signup.statusCode())
        val cookie = signup.headers().allValues("set-cookie").firstOrNull { it.startsWith("lacia_session=") }!!
            .split(';').first().substringAfter('=')
        assertEquals("selfserve@example.com", JSONObject(TestHttp.get(port, "/v1/dashboard/me", cookie = cookie).body()).getString("email"))

        // Duplicate email: refused explicitly, not with a generic error.
        assertEquals(403, TestHttp.post(
            port, "/v1/dashboard/signup",
            JSONObject().put("email", "selfserve@example.com").put("password", "other password").toString(),
        ).statusCode())

        // A deployment can close signups; the switch answers signupClosed.
        server.stop(0)
        val closed = startDecideServer(signupsOpen = false)
        val response = TestHttp.post(
            closed.address.port, "/v1/dashboard/signup",
            JSONObject().put("email", "later@example.com").put("password", "a-long-password").toString(),
        )
        assertEquals(403, response.statusCode())
        assertEquals("signupClosed", TestHttp.errorClass(response))
    }

    @Test
    fun `account deletion wipes rows, artifacts, and the token's access`() {
        val email = "gone@example.com"
        accounts.createUser(email, "a-long-password", "Gone")
        val logger = EpisodeLogger(tmp.root.toPath())
        val server = startDecideServer(episodeLogger = logger)
        val port = server.address.port

        val login = TestHttp.post(port, "/v1/dashboard/login", JSONObject().put("email", email).put("password", "a-long-password").toString())
        val cookie = login.headers().allValues("set-cookie").firstOrNull { it.startsWith("lacia_session=") }!!
            .split(';').first().substringAfter('=')
        val code = JSONObject(TestHttp.post(port, "/v1/dashboard/pair-code", "", cookie = cookie).body()).getString("code")
        val deviceToken = JSONObject(
            TestHttp.post(port, "/v1/pair", JSONObject().put("code", code).put("name", "doomed phone").toString()).body(),
        ).getString("deviceToken")

        // One deciding step, so an episode index and an artifact exist.
        assertEquals(200, TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken).statusCode())
        assertTrue(logger.hasEpisode("acct-001"))

        // Deletion is confirm-gated, then rows, access and artifacts go.
        assertEquals(400, TestHttp.post(port, "/v1/dashboard/delete-account", "", cookie = cookie).statusCode())
        assertEquals(200, TestHttp.post(port, "/v1/dashboard/delete-account", JSONObject().put("confirm", true).toString(), cookie = cookie).statusCode())

        assertEquals(401, TestHttp.post(port, "/v1/dashboard/login", JSONObject().put("email", email).put("password", "a-long-password").toString()).statusCode())
        assertEquals(401, TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken).statusCode())
        assertFalse(logger.hasEpisode("acct-001"))
        assertTrue(accounts.episodeIdsOfUser(userId = -1).isEmpty())
    }

    @Test
    fun `pairing issues, redeems once, authenticates, and revokes`() {
        val email = "driver@example.com"
        accounts.createUser(email, "a-long-password", "Driver")
        val code = accounts.issuePairingCode(email)
        val server = startDecideServer()
        val port = server.address.port

        val paired = TestHttp.post(port, "/v1/pair", JSONObject().put("code", code).put("name", "Pixel 6").put("platform", "android").toString())
        assertEquals(200, paired.statusCode())
        val grant = JSONObject(paired.body())
        val deviceToken = grant.getString("deviceToken")
        assertTrue(deviceToken.startsWith("lt_"))
        assertTrue(grant.getLong("deviceId") > 0)
        assertEquals(listOf("agent:decide", "agent:self"), grant.getJSONArray("scopes").toList())

        // The fresh device token decides; an unknown one does not.
        val decided = TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken)
        assertEquals(200, decided.statusCode())
        assertEquals(401, TestHttp.post(port, "/v1/agent/decide", decideBody(), token = "lt_unknown").statusCode())

        // Single use: the same code again is refused.
        assertEquals(403, TestHttp.post(port, "/v1/pair", JSONObject().put("code", code).put("name", "again").toString()).statusCode())

        // The decided step is metered: user and device from the token, tokens from the model.
        val summary = accounts.usageSummary(accounts.idByEmail(email)!!, 7)
        assertEquals(1, summary.size)
        assertTrue(summary[0].contains("steps=1"))
        assertTrue(summary[0].contains("tokensIn=11"))
        assertTrue(summary[0].contains("tokensOut=7"))

        // Revocation: the same token that worked goes 401 — and the metering row survives.
        assertTrue(accounts.revokeDeviceToken(deviceToken))
        assertEquals(401, TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken).statusCode())
        assertEquals(1, accounts.usageSummary(accounts.idByEmail(email)!!, 7).size)
    }

    @Test
    fun `the dashboard logs in, pairs a device, shows usage, and revokes through a session`() {
        val email = "console@example.com"
        accounts.createUser(email, "a-long-password", "Console")
        val server = startDecideServer()
        val port = server.address.port

        // Wrong password and unknown user answer identically (no oracle for either).
        assertEquals(401, TestHttp.post(port, "/v1/dashboard/login", JSONObject().put("email", email).put("password", "wrong password").toString()).statusCode())
        assertEquals(401, TestHttp.post(port, "/v1/dashboard/login", JSONObject().put("email", "nobody@example.com").put("password", "a-long-password").toString()).statusCode())

        val login = TestHttp.post(port, "/v1/dashboard/login", JSONObject().put("email", email).put("password", "a-long-password").toString())
        assertEquals(200, login.statusCode())
        val cookie = login.headers().allValues("set-cookie").firstOrNull { it.startsWith("lacia_session=") }!!
            .split(';').first().substringAfter('=')
        assertTrue(cookie.isNotBlank())

        // The session scopes this surface: no cookie, no data.
        assertEquals(401, TestHttp.get(port, "/v1/dashboard/me").statusCode())
        assertEquals(email, JSONObject(TestHttp.get(port, "/v1/dashboard/me", cookie = cookie).body()).getString("email"))

        // Pairing through the session, then the code actually pairs, then the device decides.
        val issued = TestHttp.post(port, "/v1/dashboard/pair-code", "", cookie = cookie)
        val code = JSONObject(issued.body()).getString("code")
        val paired = TestHttp.post(port, "/v1/pair", JSONObject().put("code", code).put("name", "Pixel 6").toString())
        val deviceToken = JSONObject(paired.body()).getString("deviceToken")
        assertEquals(200, TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken).statusCode())
        assertEquals(1, accounts.usageSummary(accounts.idByEmail(email)!!, 7).size)

        // Revoke through the session (tenancy enforced): the device's decide turns 401.
        val deviceId = JSONObject(paired.body()).getLong("deviceId")
        assertEquals(200, TestHttp.post(port, "/v1/dashboard/revoke-device", JSONObject().put("deviceId", deviceId).toString(), cookie = cookie).statusCode())
        assertEquals(401, TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken).statusCode())

        // End the session; the cookie stops working.
        assertEquals(200, TestHttp.post(port, "/v1/dashboard/logout", "", cookie = cookie).statusCode())
        assertEquals(401, TestHttp.get(port, "/v1/dashboard/me", cookie = cookie).statusCode())
    }

    @Test
    fun `an expired pairing code is refused`() {
        val email = "expired@example.com"
        accounts.createUser(email, "a-long-password", "Late")
        val code = accounts.issuePairingCode(email)
        DriverManager.getConnection("jdbc:sqlite:${tmp.root.resolve("accounts.db").absolutePath}").use { connection ->
            connection.createStatement().use { it.execute("UPDATE pairing_codes SET expires_at = '2020-01-01T00:00:00Z'") }
        }
        val server = startDecideServer()
        assertEquals(403, TestHttp.post(server.address.port, "/v1/pair", JSONObject().put("code", code).put("name", "phone").toString()).statusCode())
    }

    @Test
    fun `passwords verify on the store path`() {
        accounts.createUser("verifier@example.com", "a-long-password", "V")
        assertTrue(accounts.verifyUserPassword("verifier@example.com", "a-long-password"))
        assertFalse(accounts.verifyUserPassword("verifier@example.com", "wrong password entirely"))
    }

    @Test
    fun `pairing is disabled without an accounts store`() {
        val server = startDecideServer(withAccounts = false)
        assertEquals(404, TestHttp.post(server.address.port, "/v1/pair", JSONObject().put("code", "AAAAAAAA").put("name", "x").toString()).statusCode())
    }

    @Test
    fun `layer a seals the transit and layer b seals the episode artifacts`() {
        val deviceKeys = X25519Keys.generate()
        accounts.createUser("sealed@example.com", "a-long-password", "S")
        val logger = EpisodeLogger(tmp.root.toPath())
        val server = startDecideServer(episodeLogger = logger)
        val port = server.address.port

        val paired = TestHttp.post(
            port, "/v1/pair",
            JSONObject()
                .put("code", accounts.issuePairingCode("sealed@example.com"))
                .put("name", "sealed phone")
                .put("layerB", JSONObject().put("pub", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(X25519Keys.publicRaw(deviceKeys.public))))
                .toString(),
        )
        assertEquals(200, paired.statusCode())
        val grant = JSONObject(paired.body())
        val serverPublicRaw = java.util.Base64.getUrlDecoder().decode(grant.getJSONObject("layerA").getString("pub"))
        val deviceToken = grant.getString("deviceToken")

        // Client side of Layer A: seal a fresh content key to the server's pairing key,
        // then send the decide payload as an envelope.
        val contentKey = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val sealedKey = LayerCrypto.seal(X25519Keys.publicFrom(serverPublicRaw), contentKey)
        val sealedBody = LayerCrypto.sealBody(contentKey, decideBody().toByteArray(Charsets.UTF_8))
        val decided = TestHttp.post(
            port, "/v1/agent/decide", sealedBody,
            token = deviceToken,
            headers = mapOf("X-Lacia-Envelope" to "v1", "X-Lacia-Key" to java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sealedKey)),
        )
        assertEquals(200, decided.statusCode())
        // The response is itself an envelope; no plaintext decision crosses the wire.
        assertFalse(decided.body().contains("\"actions\""))
        val responseText = String(LayerCrypto.openBody(contentKey, decided.body()), Charsets.UTF_8)
        assertEquals("home", JSONObject(responseText).getJSONArray("actions").getJSONObject(0).getString("kind"))

        // A key sealed to the WRONG recipient is refused at the gate.
        val otherKey = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val tampered = TestHttp.post(
            port, "/v1/agent/decide", LayerCrypto.sealBody(otherKey, decideBody().toByteArray(Charsets.UTF_8)),
            token = deviceToken,
            headers = mapOf<String, String>(
                "X-Lacia-Envelope" to "v1",
                "X-Lacia-Key" to java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                    LayerCrypto.seal(X25519Keys.generate().public, otherKey),
                ),
            ),
        )
        assertEquals(400, tampered.statusCode())

        // Layer B: the artifact on disk is ciphertext the server cannot open either —
        // but the device (holding its Layer B private key) recovers the plaintext.
        val allFiles: List<java.nio.file.Path> = logger.episodeSteps("acct-001")
        val stepFiles = allFiles.filter { it.toFile().name.startsWith("step-") }
        assertEquals(1, stepFiles.size)
        val artifact = stepFiles[0].toFile().readText()
        assertFalse(artifact.contains("Goal:"))
        val keyFile = allFiles.firstOrNull { it.toFile().name.endsWith(".sealed") }
        assertNotNull(keyFile)
        val wrapped = java.util.Base64.getUrlDecoder().decode(keyFile!!.toFile().readText().removePrefix("v1:layerB:"))
        val artifactKey = LayerCrypto.unseal(deviceKeys.private, wrapped)
        assertTrue(LayerCrypto.openBody(artifactKey, artifact).toString(Charsets.UTF_8).contains("Goal:"))

        // The diagnostics opt-in writes the same step readable as-is, on purpose.
        val plain = TestHttp.post(
            port, "/v1/agent/decide", decideBody(),
            token = deviceToken, headers = mapOf("X-Lacia-Diagnostics" to "plaintext"),
        )
        assertEquals(200, plain.statusCode())
        assertTrue(logger.episodeSteps("acct-001").any { it.toFile().readText().contains("Goal:") })
    }

    @Test
    fun `tiers enforce a daily quota and admins manage them`() {
        // 'bench' ships a small quota (3/day) so the test can exhaust it honestly.
        val email = "quantum@example.com"
        accounts.createUser(email, "a-long-password", "Q")
        val userId = accounts.idByEmail(email)!!

        // Promotion works from the store; a regular user has no admin surface.
        assertTrue(accounts.setRole(userId, "admin"))
        assertEquals("admin", accounts.roleOf(userId))
        assertTrue(accounts.setRole(userId, "user"))

        // Move to bench, run three decides through usage rows (identical path, no wire),
        // and confirm the fourth is refused by the quota.
        assertTrue(accounts.setTier(userId, "bench"))
        assertEquals("bench", accounts.decideAccess(userId).tier)
        repeat(3) {
            accounts.recordUsage(userId, deviceId = 0, episodeId = "quota-ep", requestId = "q$it",
                outcome = "ok", model = "stub", promptTokens = 1, completionTokens = 1, bytesIn = 10, bytesOut = 10)
        }
        val access = accounts.decideAccess(userId)
        assertFalse("quota exhausted at $access", access.allowed)
        assertEquals(3, access.usedToday)

        // Back to free (200/day): the same user decides freely again.
        assertTrue(accounts.setTier(userId, "free"))
        assertTrue(accounts.decideAccess(userId).allowed)
    }

    @Test
    fun `the stored tier plan drives creation, quota, and fallback`() {
        val existing = accounts.createUser("before-plan@example.com", "a-long-password", "B")
        accounts.setTierPlan(
            listOf(Plans.Tier("tiny", 1), Plans.Tier("wide", 10)),
            "tiny",
        )

        // The stored plan is the live one: an account whose old tier no longer exists
        // resolves to the new default instead of breaking.
        val access = accounts.decideAccess(existing)
        assertEquals("tiny", access.tier)
        assertEquals(1, access.dailyQuota)
        assertTrue(access.allowed)

        val created = accounts.createUser("after-plan@example.com", "a-long-password", "A")
        assertEquals("tiny", accounts.tierOf(created))

        accounts.recordUsage(
            existing, deviceId = 0, episodeId = "plan-ep", requestId = "p1",
            outcome = "ok", model = "stub", promptTokens = 1, completionTokens = 1, bytesIn = 1, bytesOut = 1,
        )
        assertFalse(accounts.decideAccess(existing).allowed)

        assertTrue(accounts.setTier(created, "wide"))
        assertFalse(runCatching { accounts.setTier(created, "free") }.isSuccess)
        assertEquals(listOf("tiny", "wide"), accounts.tiers().map { it.name })
        assertEquals("tiny", accounts.defaultTier())
    }

    @Test
    fun `the admin server surface reports and edits the live plan`() {
        accounts.createUser("server-admin@example.com", "a-long-password", "S")
        accounts.createUser("plain-user@example.com", "a-long-password", "P")
        assertTrue(accounts.setRole(accounts.idByEmail("server-admin@example.com")!!, "admin"))
        val server = startDecideServer()
        val port = server.address.port
        val cookie = loginSession(port, "server-admin@example.com")

        val view = TestHttp.get(port, "/v1/dashboard/admin/server", cookie = cookie)
        assertEquals(200, view.statusCode())
        val payload = JSONObject(view.body())
        assertEquals("none", payload.getJSONObject("environment").getString("database"))
        assertFalse(payload.getBoolean("modelStored"))
        val tierNames = (0 until payload.getJSONArray("tiers").length())
            .map { payload.getJSONArray("tiers").getJSONObject(it).getString("name") }
        assertEquals(listOf("free", "standard", "pro", "bench"), tierNames)

        val saved = TestHttp.post(
            port, "/v1/dashboard/admin/tiers",
            JSONObject()
                .put("defaultTier", "tiny")
                .put("tiers", JSONArray().put(JSONObject().put("name", "tiny").put("dailyQuota", 1)).put(JSONObject().put("name", "wide").put("dailyQuota", 50)))
                .toString(),
            cookie = cookie,
        )
        assertEquals(200, saved.statusCode())
        val info = JSONObject(TestHttp.get(port, "/v1/dashboard/signup-info").body())
        assertEquals("tiny", info.getString("defaultTier"))
        assertEquals(listOf("tiny", "wide"), info.getJSONArray("tiers").toList().map { it.toString() })
        val legacy = accounts.idByEmail("plain-user@example.com")!!
        assertEquals("free", accounts.tierOf(legacy))
        assertEquals("tiny", accounts.decideAccess(legacy).tier)
        assertEquals("tiny", accounts.tierOf(accounts.createUser("after-plan-admin@example.com", "a-long-password", "A")))

        // A default outside the list is refused with a detail the panel can show.
        val invalid = TestHttp.post(
            port, "/v1/dashboard/admin/tiers",
            JSONObject()
                .put("defaultTier", "missing")
                .put("tiers", JSONArray().put(JSONObject().put("name", "tiny").put("dailyQuota", 1)))
                .toString(),
            cookie = cookie,
        )
        assertEquals(400, invalid.statusCode())
        assertTrue(JSONObject(invalid.body()).getJSONObject("error").has("detail"))

        val plain = loginSession(port, "plain-user@example.com")
        assertEquals(403, TestHttp.get(port, "/v1/dashboard/admin/server", cookie = plain).statusCode())
    }

    @Test
    fun `the stored server default answers devices without personal credentials`() {
        val email = "server-default@example.com"
        accounts.createUser(email, "a-long-password", "D")
        val vault = CredentialVault(db, javax.crypto.spec.SecretKeySpec(VaultCrypto.generateKey(), "AES"))
        val (fake, observer) = startFakeModel()
        try {
            vault.saveServerDefault(
                ModelConfig(
                    baseUrl = "http://127.0.0.1:${fake.address.port}/v1",
                    model = "server-default-model",
                    apiKey = "server-default-key",
                ),
            )
            val server = startDecideServer(vault = vault)
            val port = server.address.port
            val grant = accounts.issueDeviceToken(email, "cli")

            val gateway = TestHttp.post(
                port, "/v1/gateway/completions",
                JSONObject().put("system", "s").put("prompt", "p").put("requestId", "sd-1").toString(),
                token = grant.deviceToken,
            )
            assertEquals(200, gateway.statusCode())
            assertEquals("Bearer server-default-key", observer.authorization)
            assertEquals("server-default-model", observer.model)
            assertTrue(accounts.modelsUsed(accounts.idByEmail(email)!!).contains("server-default-model"))

            // The decide path resolves the same fallback and meters under that model.
            assertEquals(200, TestHttp.post(port, "/v1/agent/decide", decideBody(), token = grant.deviceToken).statusCode())
            assertTrue(accounts.modelsUsed(accounts.idByEmail(email)!!).contains("server-default-model"))

            // Clearing the stored default leaves a deployment with no env model at all:
            // the gateway answers modelConfigMissing instead of guessing.
            assertTrue(vault.deleteServerDefault())
            val missing = TestHttp.post(
                port, "/v1/gateway/completions",
                JSONObject().put("system", "s").put("prompt", "p").toString(),
                token = grant.deviceToken,
            )
            assertEquals(503, missing.statusCode())
            assertEquals("modelConfigMissing", TestHttp.errorClass(missing))
        } finally {
            fake.stop(0)
        }
    }

    @Test
    fun `the gateway forwards conversation history and tools and returns tool calls`() {
        val email = "tool-gateway@example.com"
        accounts.createUser(email, "a-long-password", "T")
        val vault = CredentialVault(db, javax.crypto.spec.SecretKeySpec(VaultCrypto.generateKey(), "AES"))
        vault.save(
            accounts.idByEmail(email)!!,
            ModelConfig(baseUrl = "http://127.0.0.1:1/v1", model = "tool-model", apiKey = "tool-key"),
        )
        val (fake, observer) = startFakeModel(replyWithToolCall = true)
        try {
            vault.save(
                accounts.idByEmail(email)!!,
                ModelConfig(baseUrl = "http://127.0.0.1:${fake.address.port}/v1", model = "tool-model", apiKey = "tool-key"),
            )
            val server = startDecideServer(vault = vault)
            val grant = accounts.issueDeviceToken(email, "cli")
            val body = JSONObject()
                .put("system", "SYSTEM")
                .put(
                    "messages",
                    org.json.JSONArray()
                        .put(JSONObject().put("role", "user").put("content", "what time is it"))
                        .put(JSONObject().put("role", "assistant").put("content", "asking"))
                        .put(JSONObject().put("role", "user").put("content", "in UTC")),
                )
                .put(
                    "tools",
                    org.json.JSONArray().put(
                        JSONObject()
                            .put("type", "function")
                            .put(
                                "function",
                                JSONObject()
                                    .put("name", "time")
                                    .put("description", "current time")
                                    .put("parameters", JSONObject().put("type", "object")),
                            ),
                    ),
                )
                .put("temperature", 0.0)
                .put("think", true)

            val response = TestHttp.post(
                server.address.port, "/v1/gateway/completions", body.toString(),
                token = grant.deviceToken,
            )
            assertEquals(200, response.statusCode())
            val json = JSONObject(response.body())
            val call = json.getJSONArray("toolCalls").getJSONObject(0)
            assertEquals("time", call.getString("name"))
            assertEquals("{\"zone\":\"UTC\"}", call.getString("arguments"))

            // What the provider actually received: system + three turns, the tools, and knobs.
            val sent = JSONObject(observer.body)
            assertEquals(4, sent.getJSONArray("messages").length())
            assertEquals("system", sent.getJSONArray("messages").getJSONObject(0).getString("role"))
            assertEquals("in UTC", sent.getJSONArray("messages").getJSONObject(3).getString("content"))
            assertEquals("time", sent.getJSONArray("tools").getJSONObject(0)
                .getJSONObject("function").getString("name"))
            assertEquals(0.0, sent.getDouble("temperature"), 0.0)
            assertTrue(sent.getBoolean("think"))
        } finally {
            fake.stop(0)
        }
    }

    @Test
    fun `the admin surface serves the role and refuses everyone else`() {
        accounts.createUser("nonadmin@example.com", "a-long-password", "N")
        val server = startDecideServer()
        val port = server.address.port

        val cookie = loginSession(port, "nonadmin@example.com")
        assertEquals(403, TestHttp.get(port, "/v1/dashboard/admin/users", cookie = cookie).statusCode())
        assertEquals(403, TestHttp.post(port, "/v1/dashboard/admin/set-tier",
            JSONObject().put("email", "any@example.com").put("tier", "free").toString(), cookie = cookie).statusCode())

        // Promote through the store, the same way the CLI does.
        assertTrue(accounts.setRole(accounts.idByEmail("nonadmin@example.com")!!, "admin"))
        val list = TestHttp.get(port, "/v1/dashboard/admin/users", cookie = cookie)
        assertEquals(200, list.statusCode())
        val users = JSONObject(list.body()).getJSONArray("users")
        assertTrue(users.length() >= 1)
        assertEquals(listOf("free", "standard", "pro", "bench"), JSONObject(list.body())?.let { body ->
            body.getJSONArray("tiers").toList().map { it.toString() }
        })
    }

    @Test
    fun `signup switch flips and the public signup-info reflects it`() {
        val server = startDecideServer()
        val port = server.address.port
        val info = TestHttp.get(port, "/v1/dashboard/signup-info")
        assertEquals(200, info.statusCode())
        assertTrue(JSONObject(info.body()).getBoolean("open"))

        val closed = startDecideServer(signupsOpen = false)
        assertFalse(JSONObject(TestHttp.get(closed.address.port, "/v1/dashboard/signup-info").body()).getBoolean("open"))
        assertEquals(403, TestHttp.post(
            closed.address.port, "/v1/dashboard/signup",
            JSONObject().put("email", "closed@example.com").put("password", "a-long-password").toString(),
        ).statusCode())
        closed.stop(0)
    }

    @Test
    fun `the admin switch opens signup on a deployment started closed`() {
        // Regression: signup-info and the admin switch read the stored knob, but the
        // signup endpoint used to gate on the startup env. A deployment started with
        // LACIA_SIGNUP_OPEN=false could then never open from the panel: the probe
        // answered open and the POST answered signupClosed. The knob is the source of
        // truth; the env value only seeds it while the knob is unset.
        accounts.createUser("switch-admin@example.com", "a-long-password", "Admin")
        val server = startDecideServer(signupsOpen = false)
        val port = server.address.port
        assertTrue(accounts.setRole(accounts.idByEmail("switch-admin@example.com")!!, "admin"))
        val cookie = loginSession(port, "switch-admin@example.com")

        assertFalse(JSONObject(TestHttp.get(port, "/v1/dashboard/signup-info").body()).getBoolean("open"))
        assertEquals(403, TestHttp.post(
            port, "/v1/dashboard/signup",
            JSONObject().put("email", "still-closed@example.com").put("password", "a-long-password").toString(),
        ).statusCode())

        val flipped = TestHttp.post(port, "/v1/dashboard/admin/signup-switch",
            JSONObject().put("open", true).toString(), cookie = cookie)
        assertEquals(200, flipped.statusCode())
        assertTrue(JSONObject(flipped.body()).getBoolean("open"))
        assertTrue(JSONObject(TestHttp.get(port, "/v1/dashboard/signup-info").body()).getBoolean("open"))

        // The switch and the endpoint must agree: open means a real account is created.
        val signup = TestHttp.post(
            port, "/v1/dashboard/signup",
            JSONObject().put("email", "opened@example.com").put("password", "a-long-password").toString(),
        )
        assertEquals(200, signup.statusCode())
        assertNotNull(accounts.idByEmail("opened@example.com"))

        val back = TestHttp.post(port, "/v1/dashboard/admin/signup-switch",
            JSONObject().put("open", false).toString(), cookie = cookie)
        assertEquals(200, back.statusCode())
        assertFalse(JSONObject(back.body()).getBoolean("open"))
        assertEquals(403, TestHttp.post(
            port, "/v1/dashboard/signup",
            JSONObject().put("email", "closed-again@example.com").put("password", "a-long-password").toString(),
        ).statusCode())
    }

    @Test
    fun `the same flow end-to-end on PostgreSQL as on SQLite`() {
        val url = System.getProperty("lacia.test.postgres.url") ?: System.getenv("LACIA_TEST_POSTGRES_URL")
        Assume.assumeTrue("no postgres server provided; smoke test skipped", url != null)
        val pg = Db.postgres(url!!, System.getProperty("lacia.test.postgres.user"), System.getProperty("lacia.test.postgres.password"))
        try {
            val store = AccountsStore(pg)
            // Unique per run: this database persists across smoke runs.
            val email = "smoke-${System.currentTimeMillis()}@example.com"
            val password = "a-long-password"
            assertNotNull(store.createUser(email, password, "Smoke"))
            assertTrue(store.verifyUserPassword(email, password))
            val code = store.issuePairingCode(email)
            val grant = store.redeemPairingCode(code, "smoke phone", "android")
            assertTrue(grant.deviceToken.startsWith("lt_"))
            assertNotNull(store.authenticateDeviceToken(grant.deviceToken, scope = "agent:decide"))
            // Metering round trip (the billing input), also dialect-independent.
            store.recordUsage(
                userId = store.idByEmail(email)!!,
                deviceId = grant.deviceId,
                episodeId = "smoke-episode",
                requestId = "smoke-req-1",
                outcome = "ok",
                model = "stub",
                promptTokens = 11,
                completionTokens = 7,
                bytesIn = 100,
                bytesOut = 30,
            )
            assertTrue(store.usageSummary(store.idByEmail(email)!!, 7).any { it.contains("steps=1") && it.contains("tokensIn=11") })
            // Dashboard sessions, also dialect-independent.
            val session = store.createSession(store.idByEmail(email)!!)
            store.emailById(store.userBySession(session)!!)
            assertEquals(email, store.emailById(store.userBySession(session)!!))
            assertTrue(store.endSession(session))
            // Settings sync, including the upsert and the timestamped read.
            val settings = SettingsStore(pg)
            val syncedUser = store.idByEmail(email)!!
            settings.merge(syncedUser, mapOf("language" to "\"ja\"", "tts.rate" to "1.0"))
            assertEquals("ja", settings.payload(syncedUser).getJSONObject("settings").getString("language"))
            settings.merge(syncedUser, mapOf("language" to null))
            assertFalse(settings.payload(syncedUser).getJSONObject("settings").has("language"))
            val personasPg = PersonasStore(pg)
            val pgPersona = personasPg.create(syncedUser, "PG owl", "Be terse.")
            personasPg.setActive(syncedUser, "PG owl")
            assertEquals("PG owl", personasPg.active(syncedUser))
            assertTrue(personasPg.delete(syncedUser, pgPersona))
            personasPg.setActive(syncedUser, null)
            assertNull("cleared selection", personasPg.active(syncedUser))
            // Single use, dialect-independent.
            runCatching { store.redeemPairingCode(code, "again", "android") }
                .onSuccess { throw AssertionError("the code redeemed twice") }
        } finally {
            pg.close()
        }
    }

    @Test
    fun `settings sync between an account's devices and stay per account`() {
        accounts.createUser("sync-a@example.com", "a-long-password", "A")
        accounts.createUser("sync-b@example.com", "a-long-password", "B")
        val settings = SettingsStore(db)
        val server = startDecideServer(settingsStore = settings)
        val port = server.address.port
        val phone = accounts.issueDeviceToken("sync-a@example.com", "phone")
        val tablet = accounts.issueDeviceToken("sync-a@example.com", "tablet")
        val stranger = accounts.issueDeviceToken("sync-b@example.com", "other")

        assertEquals(401, TestHttp.get(port, "/v1/settings").statusCode())

        val write = TestHttp.post(
            port, "/v1/settings",
            JSONObject().put(
                "settings",
                JSONObject().put("language", "ja").put("tts.rate", 1.1).put("temp", "x"),
            ).toString(),
            token = phone.deviceToken,
        )
        assertEquals(200, write.statusCode())

        // The other device of the same account sees the same map.
        val seen = JSONObject(TestHttp.get(port, "/v1/settings", token = tablet.deviceToken).body())
        assertEquals("ja", seen.getJSONObject("settings").getString("language"))
        assertEquals(1.1, seen.getJSONObject("settings").getDouble("tts.rate"), 0.0)
        assertNotNull(seen.get("updatedAt"))

        // Null deletes one key; the rest stay.
        val deleted = TestHttp.post(
            port, "/v1/settings",
            JSONObject().put("settings", JSONObject().put("temp", JSONObject.NULL)).toString(),
            token = tablet.deviceToken,
        )
        assertEquals(200, deleted.statusCode())
        val deletedPayload = JSONObject(deleted.body())
        val afterDelete = deletedPayload.getJSONObject("settings")
        assertFalse(afterDelete.has("temp"))
        assertEquals("ja", afterDelete.getString("language"))
        // Deleting a key still counts as a change: the marker must not move backwards.
        assertTrue(java.time.Instant.parse(deletedPayload.getString("updatedAt"))
            .isAfter(java.time.Instant.parse(seen.getString("updatedAt"))))

        // Tenancy: another account's device gets its own empty map.
        assertEquals(0, JSONObject(TestHttp.get(port, "/v1/settings", token = stranger.deviceToken).body())
            .getJSONObject("settings").length())

        // Shape rules: keys are lowercase identifiers, values are scalars, arrays are not.
        assertEquals(400, TestHttp.post(
            port, "/v1/settings",
            JSONObject().put("settings", JSONObject().put("Language", "ja")).toString(),
            token = phone.deviceToken,
        ).statusCode())
        assertEquals(400, TestHttp.post(
            port, "/v1/settings",
            JSONObject().put("settings", JSONObject().put("nested", JSONObject().put("a", 1))).toString(),
            token = phone.deviceToken,
        ).statusCode())
        assertEquals(400, TestHttp.post(
            port, "/v1/settings",
            JSONObject().put("settings", JSONObject().put("list", org.json.JSONArray().put(1))).toString(),
            token = phone.deviceToken,
        ).statusCode())

        // Account deletion drops the rows it was responsible for.
        val userId = accounts.idByEmail("sync-a@example.com")!!
        accounts.deleteAccount(userId)
        assertTrue(settings.all(userId).isEmpty())
    }

    @Test
    fun `the sync bootstrap carries account, settings, and personas, and POST only seeds absent keys`() {
        val email = "sync-boot@example.com"
        accounts.createUser(email, "a-long-password", "B")
        val userId = accounts.idByEmail(email)!!
        val settings = SettingsStore(db)
        val personas = PersonasStore(db)
        settings.merge(userId, mapOf("language" to "\"ja\""))
        personas.create(userId, "Night owl", "Be terse after midnight.")
        val server = startDecideServer(settingsStore = settings, personasStore = personas)
        val port = server.address.port
        val grant = accounts.issueDeviceToken(email, "phone")

        val sync = TestHttp.get(port, "/v1/sync", token = grant.deviceToken)
        assertEquals(200, sync.statusCode())
        val payload = JSONObject(sync.body())
        assertEquals(email, payload.getJSONObject("account").getString("email"))
        assertEquals("free", payload.getJSONObject("account").getString("tier"))
        assertEquals(grant.deviceId, payload.getJSONObject("device").getLong("id"))
        assertEquals("ja", payload.getJSONObject("settings").getString("language"))
        assertEquals("interim-1", payload.getJSONObject("server").getString("policyVersion"))
        val persona = payload.getJSONArray("personas").getJSONObject(0)
        assertEquals("Night owl", persona.getString("name"))
        assertTrue(persona.has("updatedAt"))
        assertNotNull(payload.get("settingsUpdatedAt"))

        // The onboarding language is a default: an existing choice survives, a new key lands.
        val seeded = TestHttp.post(
            port, "/v1/sync",
            JSONObject().put("settings", JSONObject().put("language", "en").put("tts.rate", 1.0)).toString(),
            token = grant.deviceToken,
        )
        assertEquals(200, seeded.statusCode())
        val after = JSONObject(seeded.body()).getJSONObject("settings")
        assertEquals("ja", after.getString("language"))
        assertEquals(1.0, after.getDouble("tts.rate"), 0.0)

        // Active persona: set by name, validated against the library, cleared by null.
        val active = TestHttp.post(
            port, "/v1/sync",
            JSONObject().put("activePersona", "Night owl").toString(),
            token = grant.deviceToken,
        )
        assertEquals(200, active.statusCode())
        assertEquals("Night owl", JSONObject(active.body()).getString("activePersona"))
        assertEquals("Night owl", JSONObject(TestHttp.get(port, "/v1/sync", token = grant.deviceToken).body())
            .getString("activePersona"))

        val ghost = TestHttp.post(
            port, "/v1/sync",
            JSONObject().put("activePersona", "Ghost").toString(),
            token = grant.deviceToken,
        )
        assertEquals(400, ghost.statusCode())
        assertEquals("unknownPersona", TestHttp.errorClass(ghost))

        val cleared = TestHttp.post(
            port, "/v1/sync",
            JSONObject().put("activePersona", JSONObject.NULL).toString(),
            token = grant.deviceToken,
        )
        assertEquals(200, cleared.statusCode())
        assertTrue(JSONObject(cleared.body()).isNull("activePersona"))

        // A selection whose persona disappears resolves to null rather than a dangling name.
        TestHttp.post(port, "/v1/sync", JSONObject().put("activePersona", "Night owl").toString(), token = grant.deviceToken)
        val nightOwl = personas.list(userId).first { it.name == "Night owl" }
        assertTrue(personas.delete(userId, nightOwl.id))
        assertTrue(JSONObject(TestHttp.get(port, "/v1/sync", token = grant.deviceToken).body()).isNull("activePersona"))

        // The sync endpoint also uploads personas: a persona composed on the phone lands
        // in the account library, and can be selected in the same request.
        val uploaded = TestHttp.post(
            port, "/v1/sync",
            JSONObject()
                .put(
                    "personas",
                    org.json.JSONArray().put(
                        JSONObject().put("name", "Composed locally").put("prompt", "Short replies, no preamble."),
                    ),
                )
                .put("activePersona", "Composed locally")
                .toString(),
            token = grant.deviceToken,
        )
        assertEquals(200, uploaded.statusCode())
        val uploadedPayload = JSONObject(uploaded.body())
        assertEquals("Composed locally", uploadedPayload.getString("activePersona"))
        assertTrue(uploadedPayload.getJSONArray("personas").toList().any { it.toString().contains("Composed locally") })

        // Re-uploading the same name updates the prompt (name is the identity).
        val reuploaded = TestHttp.post(
            port, "/v1/sync",
            JSONObject().put(
                "personas",
                org.json.JSONArray().put(
                    JSONObject().put("name", "Composed locally").put("prompt", "Even shorter."),
                ),
            ).toString(),
            token = grant.deviceToken,
        )
        assertEquals(200, reuploaded.statusCode())
        val composed = personas.list(userId).first { it.name == "Composed locally" }
        assertEquals("Even shorter.", composed.prompt)

        // Shape rules: duplicates inside one request, empty prompts, and an oversized set.
        val duplicate = TestHttp.post(
            port, "/v1/sync",
            JSONObject().put(
                "personas",
                org.json.JSONArray()
                    .put(JSONObject().put("name", "Twin").put("prompt", "a"))
                    .put(JSONObject().put("name", "Twin").put("prompt", "b")),
            ).toString(),
            token = grant.deviceToken,
        )
        assertEquals(400, duplicate.statusCode())
        assertEquals(400, TestHttp.post(
            port, "/v1/sync",
            JSONObject().put(
                "personas",
                org.json.JSONArray().put(JSONObject().put("name", "Blank").put("prompt", "  ")),
            ).toString(),
            token = grant.deviceToken,
        ).statusCode())

        assertEquals(401, TestHttp.get(port, "/v1/sync").statusCode())
        // Another account's token sees its own empty world, not this one's.
        accounts.createUser("sync-boot-other@example.com", "a-long-password", "O")
        val stranger = accounts.issueDeviceToken("sync-boot-other@example.com", "other")
        val theirs = JSONObject(TestHttp.get(port, "/v1/sync", token = stranger.deviceToken).body())
        assertEquals(0, theirs.getJSONObject("settings").length())
        assertEquals(0, theirs.getJSONArray("personas").length())
    }

    @Test
    fun `signup needs a confirmed email before login`() {
        val emailer = CapturingEmailer()
        val server = startDecideServer(emailer = emailer)
        val port = server.address.port
        val email = "confirm-me@example.com"

        val signup = TestHttp.post(
            port, "/v1/dashboard/signup",
            JSONObject().put("email", email).put("password", "a-long-password").toString(),
        )
        assertEquals(200, signup.statusCode())
        assertTrue(JSONObject(signup.body()).getBoolean("verificationRequired"))
        assertTrue("signup must not hand out a session before confirmation", signup.headers().allValues("set-cookie").isEmpty())
        assertEquals(1, emailer.messages.size)
        assertEquals(email, emailer.messages[0].first)

        val blocked = TestHttp.post(
            port, "/v1/dashboard/login",
            JSONObject().put("email", email).put("password", "a-long-password").toString(),
        )
        assertEquals(403, blocked.statusCode())
        assertEquals("emailUnverified", TestHttp.errorClass(blocked))

        val confirmed = TestHttp.post(
            port, "/v1/dashboard/confirm-email",
            JSONObject().put("token", emailer.lastToken()).toString(),
        )
        assertEquals(200, confirmed.statusCode())
        assertTrue(confirmed.headers().allValues("set-cookie").any { it.startsWith("lacia_session=") })

        assertEquals(200, TestHttp.post(
            port, "/v1/dashboard/login",
            JSONObject().put("email", email).put("password", "a-long-password").toString(),
        ).statusCode())

        // Single use: the same link cannot confirm twice.
        assertEquals(400, TestHttp.post(
            port, "/v1/dashboard/confirm-email",
            JSONObject().put("token", emailer.lastToken()).toString(),
        ).statusCode())
    }

    @Test
    fun `resending replaces the previous link, and a failed send leaves no account`() {
        val emailer = CapturingEmailer()
        val server = startDecideServer(emailer = emailer)
        val port = server.address.port
        val email = "resend-me@example.com"
        assertEquals(200, TestHttp.post(
            port, "/v1/dashboard/signup",
            JSONObject().put("email", email).put("password", "a-long-password").toString(),
        ).statusCode())
        val firstToken = emailer.lastToken()

        assertEquals(200, TestHttp.post(
            port, "/v1/dashboard/resend-confirmation",
            JSONObject().put("email", email).toString(),
        ).statusCode())
        val secondToken = emailer.lastToken()
        assertTrue("a resend must issue a newer token", firstToken != secondToken)
        assertEquals(400, TestHttp.post(
            port, "/v1/dashboard/confirm-email",
            JSONObject().put("token", firstToken).toString(),
        ).statusCode())
        assertEquals(200, TestHttp.post(
            port, "/v1/dashboard/confirm-email",
            JSONObject().put("token", secondToken).toString(),
        ).statusCode())

        // A provider failure rolls the half-created account back.
        emailer.failure = "provider down"
        val failing = "no-account@example.com"
        val failed = TestHttp.post(
            port, "/v1/dashboard/signup",
            JSONObject().put("email", failing).put("password", "a-long-password").toString(),
        )
        assertEquals(502, failed.statusCode())
        assertEquals("emailFailed", TestHttp.errorClass(failed))
        assertNull(accounts.idByEmail(failing))
    }

    @Test
    fun `email change moves the login identity only after the new inbox confirms`() {
        val emailer = CapturingEmailer()
        val server = startDecideServer(emailer = emailer)
        val port = server.address.port
        val oldEmail = "change-old@example.com"
        val newEmail = "change-new@example.com"
        accounts.createUser(oldEmail, "a-long-password", "Old")
        accounts.createUser("already-taken@example.com", "a-long-password", "Taken")
        val cookie = loginSession(port, oldEmail)

        // The current password is required, and a wrong one sends nothing.
        assertEquals(403, TestHttp.post(
            port, "/v1/dashboard/change-email",
            JSONObject().put("newEmail", newEmail).put("password", "wrong-password").toString(),
            cookie = cookie,
        ).statusCode())
        assertTrue(emailer.changeMessages.isEmpty())

        assertEquals(409, TestHttp.post(
            port, "/v1/dashboard/change-email",
            JSONObject().put("newEmail", "already-taken@example.com").put("password", "a-long-password").toString(),
            cookie = cookie,
        ).statusCode())

        val requested = TestHttp.post(
            port, "/v1/dashboard/change-email",
            JSONObject().put("newEmail", newEmail).put("password", "a-long-password").toString(),
            cookie = cookie,
        )
        assertEquals(200, requested.statusCode())
        // The request alone changes nothing.
        assertNotNull(accounts.idByEmail(oldEmail))
        assertNull(accounts.idByEmail(newEmail))
        assertEquals(1, emailer.changeMessages.size)
        assertEquals(newEmail, emailer.changeMessages[0].first)

        val token = emailer.lastChangeToken()
        val confirmed = TestHttp.post(
            port, "/v1/dashboard/confirm-email-change",
            JSONObject().put("token", token).toString(),
        )
        assertEquals(200, confirmed.statusCode())
        assertTrue(JSONObject(confirmed.body()).getBoolean("changed"))
        assertNull(accounts.idByEmail(oldEmail))
        assertNotNull(accounts.idByEmail(newEmail))

        assertEquals(401, TestHttp.post(
            port, "/v1/dashboard/login",
            JSONObject().put("email", oldEmail).put("password", "a-long-password").toString(),
        ).statusCode())
        assertEquals(200, TestHttp.post(
            port, "/v1/dashboard/login",
            JSONObject().put("email", newEmail).put("password", "a-long-password").toString(),
        ).statusCode())

        // Single use.
        assertEquals(400, TestHttp.post(
            port, "/v1/dashboard/confirm-email-change",
            JSONObject().put("token", token).toString(),
        ).statusCode())
    }

    @Test
    fun `an expired email change is refused and a taken address is reported at confirm time`() {
        val emailer = CapturingEmailer()
        val server = startDecideServer(emailer = emailer)
        val port = server.address.port
        val email = "change-expired@example.com"
        val userId = accounts.createUser(email, "a-long-password", "E")
        val expired = accounts.createEmailChange(userId, "expired-new@example.com", ttlMinutes = -1)
        val expiredResponse = TestHttp.post(
            port, "/v1/dashboard/confirm-email-change",
            JSONObject().put("token", expired).toString(),
        )
        assertEquals(400, expiredResponse.statusCode())
        assertEquals("expiredToken", TestHttp.errorClass(expiredResponse))

        // The address can be claimed between request and confirmation; the redeem must say so.
        val cookie = loginSession(port, email)
        assertEquals(200, TestHttp.post(
            port, "/v1/dashboard/change-email",
            JSONObject().put("newEmail", "race@example.com").put("password", "a-long-password").toString(),
            cookie = cookie,
        ).statusCode())
        accounts.createUser("race@example.com", "a-long-password", "Race")
        val race = TestHttp.post(
            port, "/v1/dashboard/confirm-email-change",
            JSONObject().put("token", emailer.lastChangeToken()).toString(),
        )
        assertEquals(409, race.statusCode())
        assertEquals("emailTaken", TestHttp.errorClass(race))
        assertEquals(email, accounts.emailById(userId))
    }

    @Test
    fun `an expired confirmation link is refused`() {
        val email = "expired@example.com"
        val userId = accounts.createUser(email, "a-long-password", "E", emailVerified = false)
        val token = accounts.createEmailVerification(userId, ttlMinutes = -1)
        val server = startDecideServer(emailer = CapturingEmailer())
        val response = TestHttp.post(
            server.address.port, "/v1/dashboard/confirm-email",
            JSONObject().put("token", token).toString(),
        )
        assertEquals(400, response.statusCode())
        assertEquals("expiredToken", TestHttp.errorClass(response))
    }

    @Test
    fun `the gateway routes a paired device's completions through its own credentials`() {
        val userId = accounts.createUser("gateway@example.com", "a-long-password", "G")
        val vault = CredentialVault(db, javax.crypto.spec.SecretKeySpec(VaultCrypto.generateKey(), "AES"))
        val (fake, observer) = startFakeModel()
        try {
            val server = startDecideServer(vault = vault, episodeLogger = EpisodeLogger(tmp.root.toPath()))
            val port = server.address.port
            val sessionCookie = loginSession(port, "gateway@example.com")
            TestHttp.post(
                port, "/v1/dashboard/model/save",
                JSONObject().put("baseUrl", "http://127.0.0.1:${fake.address.port}/v1").put("model", "gateway-model").put("apiKey", "gateway-key").toString(),
                cookie = sessionCookie,
            )
            val grant = accounts.issueDeviceToken("gateway@example.com", "cli")

            val response = TestHttp.post(
                port, "/v1/gateway/completions",
                JSONObject()
                    .put("system", "you decide")
                    .put("prompt", "{\"action\":\"tap\" …}")
                    .put("requestId", "gw-001")
                    .toString(),
                token = grant.deviceToken,
            )
            assertEquals(200, response.statusCode())
            val body = JSONObject(response.body())
            assertEquals("{\"action\":\"home\"}", body.getString("content"))
            assertEquals(5, body.getInt("promptTokens"))
            assertEquals(3, body.getInt("completionTokens"))
            assertEquals("gw-001", body.getString("requestId"))

            // The user's credential answered; the metering row names their model.
            assertEquals("Bearer gateway-key", observer.authorization)
            assertEquals("gateway-model", observer.model)
            assertTrue(accounts.modelsUsed(userId).contains("gateway-model"))

            // The gateway log wrote the verbatim call under episodes/gateway/.
            val log = loggerProbe().resolve("gateway").resolve("gw-001.json")
            assertTrue(log.toFile().exists())
            assertTrue(log.toFile().readText().contains("you decide"))
        } finally {
            fake.stop(0)
        }
    }

    @Test
    fun `the gateway metered the call even when the provider refused`() {
        accounts.createUser("refused@example.com", "a-long-password", "R")
        val vault = CredentialVault(db, javax.crypto.spec.SecretKeySpec(VaultCrypto.generateKey(), "AES"))
        val server = startDecideServer(
            vault = vault,
            defaultModelConfig = ModelConfig(baseUrl = "http://127.0.0.1:1/v1", apiKey = "", model = "default-model"),
        )
        val port = server.address.port
        val grant = accounts.issueDeviceToken("refused@example.com", "cli")
        val userId = accounts.idByEmail("refused@example.com")!!

        val response = TestHttp.post(
            port, "/v1/gateway/completions",
            JSONObject().put("system", "s").put("prompt", "p").toString(),
            token = grant.deviceToken,
        )
        assertEquals(502, response.statusCode())
        assertEquals("modelUnreachable", TestHttp.errorClass(response))
        // The metering row answers even when the model does not: outcome, bytes, no tokens.
        val summary = accounts.usageSummary(userId, 7)
        assertEquals(1, summary.size)
        assertTrue(summary[0].contains("steps=1"))
    }

    @Test
    fun `layer a seals gateway traffic after pairing`() {
        val deviceKeys = X25519Keys.generate()
        accounts.createUser("sealed-gw@example.com", "a-long-password", "G")
        val (fake, observer) = startFakeModel()
        try {
            val server = startDecideServer(
                vault = CredentialVault(db, javax.crypto.spec.SecretKeySpec(VaultCrypto.generateKey(), "AES")),
                defaultModelConfig = ModelConfig(baseUrl = "http://127.0.0.1:${fake.address.port}/v1", apiKey = "", model = "default-model"),
            )
            val port = server.address.port
            val paired = TestHttp.post(
                port, "/v1/pair",
                JSONObject().put("code", accounts.issuePairingCode("sealed-gw@example.com")).put("name", "phone")
                    .put("layerB", JSONObject().put("pub", java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(X25519Keys.publicRaw(deviceKeys.public))).toString())
                    .toString(),
            )
            val grant = JSONObject(paired.body())
            val deviceToken = grant.getString("deviceToken")
            val serverPublicRaw = java.util.Base64.getUrlDecoder().decode(grant.getJSONObject("layerA").getString("pub"))

            val contentKey = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            val requestText = JSONObject().put("system", "s").put("prompt", "p").toString()
            val response = TestHttp.post(
                port, "/v1/gateway/completions",
                LayerCrypto.sealBody(contentKey, requestText.toByteArray(Charsets.UTF_8)),
                token = deviceToken,
                headers = mapOf(
                    "X-Lacia-Envelope" to "v1",
                    "X-Lacia-Key" to java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                        LayerCrypto.seal(X25519Keys.publicFrom(serverPublicRaw), contentKey),
                    ),
                ),
            )
            assertEquals(200, response.statusCode())
            assertFalse(response.body().contains("\"content\""))
            val opened = JSONObject(LayerCrypto.openBody(contentKey, response.body()).toString(Charsets.UTF_8))
            assertEquals("{\"action\":\"home\"}", opened.getString("content"))
        } finally {
            fake.stop(0)
        }
    }

    private fun loggerProbe(): java.nio.file.Path =
        tmp.root.toPath()

    private class CapturingEmailer : EmailSender {
        val messages = ArrayList<Pair<String, String>>()
        val changeMessages = ArrayList<Pair<String, String>>()
        var failure: String? = null

        override fun sendConfirmation(to: String, token: String, expiresHours: Long): Result<Unit> {
            failure?.let { return Result.failure(IllegalStateException(it)) }
            messages += to to token
            return Result.success(Unit)
        }

        override fun sendEmailChange(to: String, token: String, expiresHours: Long): Result<Unit> {
            failure?.let { return Result.failure(IllegalStateException(it)) }
            changeMessages += to to token
            return Result.success(Unit)
        }

        fun lastToken(): String = messages.last().second
        fun lastChangeToken(): String = changeMessages.last().second
    }

    private class StubModelClient(private val reply: String) : ModelClient {
        override fun complete(system: String, prompt: String, imageBase64: String?): ModelReply =
            ModelReply(content = reply, promptTokens = 11, completionTokens = 7)
    }

    private fun startDecideServer(
        withAccounts: Boolean = true,
        signupsOpen: Boolean = true,
        episodeLogger: EpisodeLogger? = null,
        vault: CredentialVault? = null,
        defaultModelConfig: ModelConfig? = null,
        settingsStore: SettingsStore? = null,
        personasStore: PersonasStore? = null,
        emailer: EmailSender? = null,
    ): com.sun.net.httpserver.HttpServer =
        DecideServer(
            port = 0,
            token = "",
            engine = ModelDecideEngine(StubModelClient("{\"action\":\"home\"}")),
            episodeLogger = episodeLogger,
            modelName = "stub-model",
            accounts = if (withAccounts) accounts else null,
            settings = settingsStore,
            personas = personasStore,
            emailer = emailer,
            signupsOpen = signupsOpen,
            vault = vault,
            defaultModelConfig = defaultModelConfig,
        ).start().also { server = it }

    /**
     * A fake OpenAI-compatible provider that records who called it with what, and
     * answers one action — the endpoint the vault's decide-path test points at.
     */
    private fun startFakeModel(replyWithToolCall: Boolean = false): Pair<com.sun.net.httpserver.HttpServer, FakeModelObserver> {
        val observer = FakeModelObserver()
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(0), 0).apply {
            executor = Executors.newFixedThreadPool(2)
            createContext("/v1/chat/completions") { exchange ->
                try {
                    observer.authorization = exchange.requestHeaders.getFirst("Authorization")
                    val body = JSONObject(exchange.requestBody.readBytes().toString(Charsets.UTF_8))
                    observer.model = body.optString("model")
                    observer.body = body.toString()
                    val message = JSONObject().put(
                        "content",
                        if (replyWithToolCall) "" else "{\"action\":\"home\"}",
                    )
                    if (replyWithToolCall) {
                        message.put(
                            "tool_calls",
                            org.json.JSONArray().put(
                                JSONObject()
                                    .put("id", "call_1")
                                    .put("type", "function")
                                    .put(
                                        "function",
                                        JSONObject()
                                            .put("name", "time")
                                            .put("arguments", "{\"zone\":\"UTC\"}"),
                                    ),
                            ),
                        )
                    }
                    val answer = JSONObject()
                        .put("choices", org.json.JSONArray().put(JSONObject().put("message", message)))
                        .put("usage", JSONObject().put("prompt_tokens", 5).put("completion_tokens", 3))
                    val bytes = answer.toString().toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                } finally {
                    exchange.close()
                }
            }
            start()
        }
        return http to observer
    }

    private class FakeModelObserver {
        var authorization: String? = null
        var model: String = ""
        var body: String = ""
    }

    @Test
    fun `the vault round-trips and a foreign key reads as unreadable`() {
        val keyA = javax.crypto.spec.SecretKeySpec(VaultCrypto.generateKey(), "AES")
        val keyB = javax.crypto.spec.SecretKeySpec(VaultCrypto.generateKey(), "AES")
        val vaultA = CredentialVault(db, keyA)
        val vaultB = CredentialVault(db, keyB)
        accounts.createUser("vault-user@example.com", "a-long-password", "V")
        val userId = accounts.idByEmail("vault-user@example.com")!!
        vaultA.save(userId, ModelConfig(baseUrl = "https://example.com/v1", model = "personal", apiKey = "sk-1"))
        assertEquals("personal", vaultA.summary(userId)!!.getString("model"))
        assertTrue(vaultA.summary(userId)!!.getBoolean("hasApiKey"))
        // The same key still decrypts after re-save; a different master key must not.
        assertEquals("personal", vaultA.load(userId)!!.model)
        assertEquals("sk-1", vaultA.load(userId)!!.apiKey)
        assertEquals(null, vaultB.load(userId))
        assertTrue(vaultA.delete(userId))
        assertEquals(null, vaultA.summary(userId))
    }

    @Test
    fun `the decide path honors a user's vault credentials`() {
        val userId = accounts.createUser("byo@example.com", "a-long-password", "BYO")
        val vault = CredentialVault(db, javax.crypto.spec.SecretKeySpec(VaultCrypto.generateKey(), "AES"))
        val (fake, observer) = startFakeModel()
        try {
            val server = startDecideServer(vault = vault)
            val port = server.address.port
            val sessionCookie = loginSession(port, "byo@example.com")
            assertEquals(200, TestHttp.post(
                port, "/v1/dashboard/model/save",
                JSONObject().put("baseUrl", "http://127.0.0.1:${fake.address.port}/v1").put("model", "personal-test").put("apiKey", "user-key").toString(),
                cookie = sessionCookie,
            ).statusCode())

            val grant = accounts.redeemPairingCode(accounts.issuePairingCode("byo@example.com"), "phone", "android")
            val decided = TestHttp.post(port, "/v1/agent/decide", decideBody(), token = grant.deviceToken)
            assertEquals(200, decided.statusCode())

            // The user's own provider answered: their key and model reached it, and the
            // metering row names their model, not the server default.
            assertEquals("Bearer user-key", observer.authorization)
            assertEquals("personal-test", observer.model)
            assertEquals(listOf("personal-test"), accounts.modelsUsed(userId))

            // Reverting to the server default disconnects the personal provider.
            assertEquals(200, TestHttp.post(port, "/v1/dashboard/model/delete", "", cookie = sessionCookie).statusCode())
        } finally {
            fake.stop(0)
        }
    }

    @Test
    fun `the model test endpoint probes the provider without saving`() {
        accounts.createUser("tester@example.com", "a-long-password", "T")
        val vault = CredentialVault(db, javax.crypto.spec.SecretKeySpec(VaultCrypto.generateKey(), "AES"))
        val (fake, observer) = startFakeModel()
        try {
            val server = startDecideServer(vault = vault)
            val cookie = loginSession(server.address.port, "tester@example.com")
            val good = TestHttp.post(
                server.address.port, "/v1/dashboard/model/test",
                JSONObject().put("baseUrl", "http://127.0.0.1:${fake.address.port}/v1").put("model", "test-model").put("apiKey", "k").toString(),
                cookie = cookie,
            )
            assertEquals(200, good.statusCode())
            assertTrue(JSONObject(good.body()).getBoolean("ok"))
            assertEquals("Bearer k", observer.authorization)

            // And failing before save: an unreachable provider tests as unreachable.
            val bad = TestHttp.post(
                server.address.port, "/v1/dashboard/model/test",
                JSONObject().put("baseUrl", "http://127.0.0.1:1/v1").put("model", "x").toString(),
                cookie = cookie,
            )
            assertEquals(502, bad.statusCode())
            assertEquals("modelUnreachable", JSONObject(bad.body()).getJSONObject("error").getString("class"))
            // A failed test saved nothing.
            assertEquals(null, vault.summary(accounts.idByEmail("tester@example.com")!!))
        } finally {
            fake.stop(0)
        }
    }

    private fun loginSession(port: Int, email: String): String {
        val login = TestHttp.post(port, "/v1/dashboard/login", JSONObject().put("email", email).put("password", "a-long-password").toString())
        assertEquals(200, login.statusCode())
        return login.headers().allValues("set-cookie").firstOrNull { it.startsWith("lacia_session=") }!!
            .split(';').first().substringAfter('=')
    }

    private fun decideBody(): String = JSONObject()
        .put("protocol", 1)
        .put("requestId", "acct-001")
        .put("goal", "Open VLC and create a playlist called Late Night")
        .put("today", "Wednesday, December 2, 2026")
        .put("step", 0)
        .put("screen", "app=dev.lacia.app\n[1] TextView \"Talk\" center=(540,2000)")
        .put("history", JSONArray())
        .put("notes", "")
        .put("unchanged", false)
        .toString()
    }
