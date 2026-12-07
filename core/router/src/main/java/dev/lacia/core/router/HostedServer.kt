package dev.lacia.core.router

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The hosted-loop server surfaces a client touches per SERVER_API_DOC.md (§1 pairing, and the
 * account surfaces a self-registering device may use): a pairing code becomes this device's
 * long-lived credential; a new account self-registers and immediately issues itself a pairing
 * code from the session the signup creates. Nothing here needs the dashboard UI.
 *
 * Every failure answers a typed body `{"error": {"class": …}}`, surfaced as
 * [HostedServerException] — callers match the class, never the status alone, because the
 * doc's rule is that clients act on classes (`pairingRejected` covers invalid, expired and
 * already-used codes without revealing which). Transport failures surface as plain
 * [IOException] for the caller's own retry policy, mirroring [HostedLlmClient].
 */
class HostedServer(
    /** The deployment base, e.g. https://lacia.canton.graphics. */
    private val baseUrl: String,
    private val timeoutMs: Int = 30_000,
) {

    /** A typed server error: status plus the body's error `class`. */
    class HostedServerException(
        val status: Int,
        val errorClass: String,
        val body: String,
    ) : IllegalStateException("hosted server HTTP $status ($errorClass)")

    /** GET /v1/dashboard/signup-info — public; tells the UI whether sign-up is open here. */
    data class SignupInfo(
        val signUpOpen: Boolean,
        val defaultTier: String,
        val tiers: List<String>,
    )

    /** One persona of the account: the dashboard's name + prompt, keyed by the server's id. */
    data class Persona(
        val serverId: Long,
        val name: String,
        val prompt: String,
    )

    /**
     * The account's persona library (SERVER_API_DOC: the persona pull). Authenticated by this
     * device's token; the account derives from the token server-side, so the phone never sees
     * another account's prompts.
     */
    fun personas(deviceToken: String): List<Persona> =
        parsePersonas(requireOk(exchange("/v1/personas", "GET", null, null, bearer = deviceToken)))

    /**
     * The fresh-install bootstrap of SERVER_API_DOC §8: account summary, shared settings, the
     * persona library, and the server's capability names in one request. When [seedSettings]
     * is given they are sent as defaults — the server inserts only keys that do not exist, so
     * a language chosen during onboarding cannot overwrite another device's choice.
     */
    data class SyncResult(
        val email: String,
        val tier: String,
        val personas: List<Persona>,
        val settings: JSONObject,
        val settingsUpdatedAt: String?,
        /** The account's active persona name, already resolved against the library. */
        val activePersona: String?,
    )

    /** One persona composed on the device, uploaded into the account library by name. */
    data class PersonaUpload(val name: String, val prompt: String)

    data class SyncRequest(
        /** Local settings offered as defaults; the server keeps an existing value. */
        val seedSettings: JSONObject? = null,
        /** Local personas to create-or-update in the account library by name. */
        val uploadPersonas: List<PersonaUpload> = emptyList(),
        val activePersona: String? = null,
        val clearActivePersona: Boolean = false,
    )

    fun sync(deviceToken: String, request: SyncRequest = SyncRequest()): SyncResult {
        val body = JSONObject()
        request.seedSettings?.takeIf { it.length() > 0 }?.let { body.put("settings", it) }
        if (request.uploadPersonas.isNotEmpty()) {
            val personas = JSONArray()
            request.uploadPersonas.forEach { persona ->
                personas.put(JSONObject().put("name", persona.name).put("prompt", persona.prompt))
            }
            body.put("personas", personas)
        }
        if (request.activePersona != null) {
            body.put("activePersona", request.activePersona)
        } else if (request.clearActivePersona) {
            body.put("activePersona", JSONObject.NULL)
        }
        val reply = if (body.length() == 0) {
            exchange("/v1/sync", "GET", null, null, bearer = deviceToken)
        } else {
            exchange("/v1/sync", "POST", body.toString(), null, bearer = deviceToken)
        }
        val json = requireOk(reply)
        val account = json.optJSONObject("account") ?: JSONObject()
        return SyncResult(
            email = account.optString("email"),
            tier = account.optString("tier"),
            personas = parsePersonas(json),
            settings = json.optJSONObject("settings") ?: JSONObject(),
            settingsUpdatedAt = if (json.isNull("settingsUpdatedAt")) null else json.optString("settingsUpdatedAt"),
            activePersona = if (json.isNull("activePersona")) null else json.optString("activePersona").takeIf { it.isNotBlank() },
        )
    }

    /**
     * Sets or clears the account's active persona by name. Server personas only: a
     * device-local persona does not exist for the account, so its selection stays local.
     * Passing null clears the shared choice.
     */
    fun setActivePersona(deviceToken: String, name: String?) {
        val body = JSONObject().put("activePersona", name ?: JSONObject.NULL).toString()
        requireOk(exchange("/v1/sync", "POST", body, null, bearer = deviceToken))
    }

    private fun parsePersonas(json: JSONObject): List<Persona> {
        val rows = json.optJSONArray("personas") ?: return emptyList()
        val result = ArrayList<Persona>(rows.length())
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            result += Persona(
                serverId = row.optLong("id"),
                name = row.optString("name"),
                prompt = row.optString("prompt"),
            )
        }
        return result
    }

    /** A signed-in account session: the `lacia_session` cookie value and its email. */
    data class AccountSession(
        val email: String,
        val sessionCookie: String,
    )

    /** The pairing grant: this device's credential and the server's Layer A public key. */
    data class PairingResult(
        val deviceId: Long,
        val deviceToken: String,
        val scopes: List<String>,
        /** 32 raw bytes; null when the deployment answered without a Layer A key. */
        val layerAPublicRaw: ByteArray?,
    )

    private class Reply(
        val status: Int,
        val body: String,
        val setCookie: String?,
    )

    private fun exchange(
        path: String,
        method: String,
        body: String?,
        cookie: String?,
        bearer: String? = null,
    ): Reply {
        val connection = (URL(endpoint(path)).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "Lacia/0.2.0 (Android)")
            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            if (!bearer.isNullOrBlank()) setRequestProperty("Authorization", "Bearer $bearer")
        }
        try {
            if (!body.isNullOrEmpty()) {
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val text = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val setCookie = connection.headerFields
                ?.filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                ?.values
                ?.flatten()
                ?.joinToString("\n")
            return Reply(status, text, setCookie)
        } finally {
            connection.disconnect()
        }
    }

    private fun endpoint(path: String): String = baseUrl.trimEnd('/') + path

    private fun requireOk(reply: Reply): JSONObject {
        if (reply.status !in 200..299) throw typedError(reply)
        return JSONObject(reply.body)
    }

    private fun typedError(reply: Reply): HostedServerException {
        val errorClass = runCatching {
            JSONObject(reply.body).getJSONObject("error").getString("class")
        }.getOrDefault("unknownError")
        return HostedServerException(reply.status, errorClass, reply.body.take(400))
    }

    // ------------------------------------------------------------------ pairing (§1)

    /**
     * The one POST that turns a dashboard-issued code into this device's credential. The
     * Layer B public half is this device's artifact-sealing key, generated on the phone and
     * passed in here; its private half never leaves the caller.
     */
    fun pair(
        code: String,
        deviceName: String,
        layerBPublicBase64Url: String?,
        platform: String = "android",
    ): PairingResult {
        val body = JSONObject()
            .put("code", code.trim())
            .put("name", deviceName.trim())
            .put("platform", platform)
        if (!layerBPublicBase64Url.isNullOrBlank()) {
            body.put("layerB", JSONObject().put("pub", layerBPublicBase64Url))
        }
        val reply = exchange("/v1/pair", "POST", body.toString(), cookie = null)
        val json = requireOk(reply)

        val layerA = json.optJSONObject("layerA")
        val layerAPublic = layerA
            ?.optString("pub", "")
            ?.takeIf { it.isNotBlank() && layerA.optString("curve") == "x25519" }
            ?.let(X25519Math::decodeBase64Url)
            ?.takeIf { it.size == 32 }

        return PairingResult(
            deviceId = json.getLong("deviceId"),
            deviceToken = json.getString("deviceToken"),
            scopes = json.optJSONArray("scopes")?.let { array -> List(array.length()) { array.getString(it) } }
                ?: emptyList(),
            layerAPublicRaw = layerAPublic,
        )
    }

    // ------------------------------------------------------------------ account (§6)

    /** GET /v1/dashboard/signup-info — public; whether this deployment accepts sign-ups. */
    fun signupInfo(): SignupInfo {
        val json = requireOk(exchange("/v1/dashboard/signup-info", "GET", null, cookie = null))
        val tiers = json.optJSONArray("tiers")?.let { array -> List(array.length()) { array.optString(it) } }
        return SignupInfo(
            signUpOpen = json.optBoolean("open", false),
            defaultTier = json.optString("defaultTier"),
            tiers = tiers ?: emptyList(),
        )
    }

    /**
     * POST /v1/dashboard/signup {email, password}. When the deployment requires email
     * confirmation the 200 carries no session; that is surfaced as
     * `emailVerificationRequired` so the caller can tell the user to check their inbox.
     */
    fun signup(email: String, password: String): AccountSession {
        val payload = JSONObject().put("email", email.trim()).put("password", password)
        val reply = exchange("/v1/dashboard/signup", "POST", payload.toString(), cookie = null)
        val json = requireOk(reply)
        if (json.optBoolean("verificationRequired", false)) {
            throw HostedServerException(reply.status, "emailVerificationRequired", reply.body.take(400))
        }
        val cookie = sessionCookieOf(reply.setCookie) ?: throw HostedServerException(
            reply.status, "invalidRequest", "/v1/dashboard/signup answered 200 without a session cookie",
        )
        return AccountSession(email = json.optString("email", email.trim()), sessionCookie = cookie)
    }

    /** Ask the server to re-send the confirmation link; the answer reveals no account state. */
    fun resendConfirmation(email: String) {
        requireOk(
            exchange(
                "/v1/dashboard/resend-confirmation",
                "POST",
                JSONObject().put("email", email.trim()).toString(),
                cookie = null,
            ),
        )
    }

    /** POST /v1/dashboard/login {email, password} — an existing account's sign-in form. */
    fun login(email: String, password: String): AccountSession =
        sessionOf("/v1/dashboard/login", email, password)

    private fun sessionOf(path: String, email: String, password: String): AccountSession {
        val payload = JSONObject().put("email", email.trim()).put("password", password)
        val reply = exchange(path, "POST", payload.toString(), cookie = null)
        val json = requireOk(reply)
        val cookie = sessionCookieOf(reply.setCookie) ?: throw HostedServerException(
            reply.status, "invalidRequest", "$path answered 200 without a session cookie",
        )
        return AccountSession(email = json.optString("email", email.trim()), sessionCookie = cookie)
    }

    /** POST /v1/dashboard/pair-code — a self-issued pairing code from an account session. */
    fun issuePairingCode(sessionCookie: String): String =
        requireOk(exchange("/v1/dashboard/pair-code", "POST", "", cookie = sessionCookie))
            .getString("code")

    /** GET /v1/dashboard/me — what the account session sees (tier, quota, role). */
    fun accountSummary(sessionCookie: String): Pair<String, String> {
        val json = requireOk(exchange("/v1/dashboard/me", "GET", null, cookie = sessionCookie))
        val subscription = json.optJSONObject("subscription")
        return json.optString("email") to subscription?.optString("tier").orEmpty()
    }

    /** The `lacia_session=<value>` pair out of whatever Set-Cookie lines the server answered with. */
    private fun sessionCookieOf(setCookie: String?): String? =
        setCookie
            ?.split("\n")
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("lacia_session=") }
            ?.substringBefore(';')
}
