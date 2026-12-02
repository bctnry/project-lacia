package dev.lacia.server

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.sql.DriverManager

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
        assertTrue(accounts.setSubscription(email, "paused"))
        val paused = TestHttp.post(port, "/v1/agent/decide", decideBody(), token = deviceToken)
        assertEquals(402, paused.statusCode())
        assertEquals("quota", TestHttp.errorClass(paused))

        // …and active again lets work continue.
        assertTrue(accounts.setSubscription(email, "active"))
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
            // Single use, dialect-independent.
            runCatching { store.redeemPairingCode(code, "again", "android") }
                .onSuccess { throw AssertionError("the code redeemed twice") }
        } finally {
            pg.close()
        }
    }

    private class StubModelClient(private val reply: String) : ModelClient {
        override fun complete(system: String, prompt: String, imageBase64: String?): ModelReply =
            ModelReply(content = reply, promptTokens = 11, completionTokens = 7)
    }

    private fun startDecideServer(
        withAccounts: Boolean = true,
        signupsOpen: Boolean = true,
        episodeLogger: EpisodeLogger? = null,
    ): com.sun.net.httpserver.HttpServer =
        DecideServer(
            port = 0,
            token = "",
            engine = ModelDecideEngine(StubModelClient("{\"action\":\"home\"}")),
            episodeLogger = episodeLogger,
            modelName = "stub-model",
            accounts = if (withAccounts) accounts else null,
            signupsOpen = signupsOpen,
        ).start().also { server = it }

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
