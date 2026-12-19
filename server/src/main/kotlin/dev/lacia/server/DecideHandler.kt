package dev.lacia.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors

/**
 * The decide endpoint over the JDK's built-in HTTP server: zero new dependencies, the
 * same choice the app's model client made for the same reasons. A hosted loop behind a
 * WebSocket (Phase 3) would revisit the transport; this server's work is auth, body
 * validation, handing the engine the request, the episode record (§4), the usage
 * metering row (§5, the billing input), the dashboard's JSON API, and the dashboard's
 * static assets.
 */
class DecideServer(
    private val port: Int,
    private val token: String,
    private val engine: DecideEngine,
    private val episodeLogger: EpisodeLogger? = null,
    private val modelDescription: String? = null,
    private val modelName: String? = null,
    private val accounts: AccountsStore? = null,
    private val personas: PersonasStore? = null,
    private val settings: SettingsStore? = null,
    private val signupsOpen: Boolean = true,
    private val vault: CredentialVault? = null,
    private val defaultModelConfig: ModelConfig? = null,
    private val bindAddress: String = "*",
    private val trustProxy: Boolean = false,
    private val emailer: EmailSender? = null,
    private val publicBaseUrl: String = "https://lacia.canton.graphics",
) {

    companion object {
        /** Stamped into every response; tests match it with the contract's "*" wildcard. */
        const val POLICY_VERSION = "interim-1"

        /** The dashboard session cookie. HttpOnly, path-scoped, server-side expiry. */
        const val SESSION_COOKIE = "lacia_session"
    }

    fun start(): HttpServer = run {
        System.setProperty("LACIA_TRUST_PROXY", System.getenv("LACIA_TRUST_PROXY") ?: (if (trustProxy) "true" else "false"))
        val socketAddress = if (bindAddress == "*" || bindAddress.isBlank()) InetSocketAddress(port) else InetSocketAddress(bindAddress, port)
        val http = HttpServer.create(socketAddress, 0)
        val workers = System.getenv("LACIA_WORKERS")?.toIntOrNull()?.coerceIn(2, 64) ?: 12
        http.executor = Executors.newFixedThreadPool(workers)
        http.createContext("/v1/agent/decide", this@DecideServer::handleDecide)
        http.createContext("/v1/pair", this@DecideServer::handlePair)
        http.createContext("/v1/personas", this@DecideServer::handlePersonas)
        http.createContext("/v1/settings", this@DecideServer::handleSettings)
        http.createContext("/v1/sync", this@DecideServer::handleSync)
        http.createContext("/v1/gateway/completions", this@DecideServer::handleGateway)
        http.createContext("/v1/dashboard", this@DecideServer::handleDashboard)
        http.createContext("/", this@DecideServer::handleRoot)
        http.start()
        return http
    }

    private fun handleRoot(exchange: HttpExchange) {
        try {
            if (exchange.requestMethod != "GET") {
                respondError(exchange, 405, "invalidRequest")
                return
            }
            when (exchange.requestURI.path) {
                "/health" -> respond(exchange, 200, JSONObject().put("ok", true).put("decide", "v1"))
                // The public site owns "/" at the proxy; a direct hit on the app goes to the
                // console so there is one front page rather than two.
                "/", "/index.html" -> {
                    exchange.responseHeaders.set("Location", "/console")
                    exchange.sendResponseHeaders(302, -1)
                }
                "/confirm" ->
                    sendStatic(exchange, "/dashboard/confirm.html", contentType = "text/html; charset=utf-8")
                "/console", "/console/" ->
                    sendStatic(exchange, "/dashboard/index.html", contentType = "text/html; charset=utf-8")
                "/console/console.js" ->
                    sendStatic(exchange, "/dashboard/console.js", contentType = "text/javascript; charset=utf-8")
                "/console/styles.css" ->
                    sendStatic(exchange, "/dashboard/styles.css", contentType = "text/css; charset=utf-8")
                "/admin", "/admin/" ->
                    sendStatic(exchange, "/dashboard/admin.html", contentType = "text/html; charset=utf-8")
                "/admin/admin.js" ->
                    sendStatic(exchange, "/dashboard/admin.js", contentType = "text/javascript; charset=utf-8")
                "/admin/styles.css" ->
                    sendStatic(exchange, "/dashboard/styles.css", contentType = "text/css; charset=utf-8")
                else -> respondError(exchange, 404, "invalidRequest")
            }
        } finally {
            exchange.close()
        }
    }

    private fun sendStatic(exchange: HttpExchange, resource: String, contentType: String) {
        val bytes = javaClass.getResourceAsStream(resource)?.use { it.readAllBytes() }
        if (bytes == null) {
            respondError(exchange, 404, "invalidRequest")
            return
        }
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /**
     * Bearer authentication on the agent API. One seeded static token (the personal
     * mode's device token, print-at-setup) or a store-backed device token with the
     * needed scope. Both may coexist: a personal instance that later adds accounts
     * keeps its seed working until it is revoked by omission.
     */
    private fun authenticate(bearer: String, scope: String): Principal? {
        // Constant-time for the seeded token: MessageDigest.isEqual on same-length
        // fixed digests removes the byte-by-byte timing signal a string compare carries.
        if (token.isNotEmpty() && bearer.length == token.length &&
            MessageDigest.isEqual(bearer.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))
        ) {
            return Principal.Seed
        }
        val store = accounts ?: return null
        return store.authenticateDeviceToken(bearer, scope)?.let { Principal.Device(it) }
    }

    private sealed interface Principal {
        /** The seeded token: full access, no metering row (personal mode has no bill). */
        object Seed : Principal

        /** A store-backed device token; carries the tenancy keys for usage records. */
        data class Device(val auth: DeviceAuth) : Principal
    }

    private fun handleDecide(exchange: HttpExchange) {
        val handlerStart = System.nanoTime()
        var requestBytesIn = 0L
        var engineTrace: EngineTrace? = null
        var request: DecideRequest? = null
        var principal: Principal? = null
        var resolvedEngine: DecideEngine = engine
        var resolvedModelName: String? = modelName
        try {
            if (exchange.requestMethod != "POST") {
                respondError(exchange, 405, "invalidRequest")
                return
            }
            // Auth before anything else: an unauthenticated request reads nothing from the body.
            val header = exchange.requestHeaders.getFirst("Authorization") ?: ""
            val bearer = if (header.startsWith("Bearer ")) header.removePrefix("Bearer ").trim() else ""
            val tried = authenticate(bearer, scope = "agent:decide")
            principal = tried
            if (principal == null) {
                respondError(exchange, 401, "auth")
                return
            }
            // The subscription stub's enforcement point (§5): a store-backed device whose
            // owner lacks an active subscription answers 402 quota. Self-heals a missing
            // row, so pre-stub users keep working.
            val storeBacked = principal as? Principal.Device
            // The tier gate (§5): subscription status + the tier's daily quota in one
            // connection — a paused owner or an exhausted quota answers 402 quota.
            // Self-heals a missing subscription row, so pre-stub users keep working.
            val access = storeBacked?.let { accounts?.decideAccess(it.auth.userId) }
            if (storeBacked != null && access?.allowed == false) {
                respondError(exchange, 402, "quota")
                return
            }
            // Per-user model credentials (Layer C): a saved, readable vault config takes
            // the place of the server's default model for this request. The engine object
            // is stateless, so a per-request instance is free.
            if (storeBacked != null && vault != null) {
                // Personal credential first, then the admin console's server default,
                // then whatever the process started with. A config equal to the startup
                // default leaves the injected engine alone (tests rely on that).
                val config = (vault.load(storeBacked.auth.userId) ?: vault.loadServerDefault())
                    ?.takeIf { it.baseUrl.isNotBlank() && it.model.isNotBlank() }
                if (config != null && config != defaultModelConfig) {
                    resolvedEngine = ModelDecideEngine(OpenAiCompatibleModelClient(baseUrl = config.baseUrl, apiKey = config.apiKey, model = config.model))
                    resolvedModelName = config.model
                }
            }
            val bodyBytes = Guard.readBodyCapped(exchange) ?: run {
                respondError(exchange, 413, "invalidRequest")
                return
            }
            requestBytesIn = bodyBytes.size.toLong()
            val device = (principal as? Principal.Device)?.auth
            // Layer A (§7): a sealed call's body is ciphertext; the transit key arrives
            // wrapped to the device's Layer A pairing key and unwraps here, inside the
            // decision process — the same "readable while processing" boundary as ever.
            val envelopeHeader = exchange.requestHeaders.getFirst("X-Lacia-Envelope")
            var contentKey: ByteArray? = null
            var requestText = bodyBytes.toString(Charsets.UTF_8)
            if (envelopeHeader == "v1") {
                if (device == null || device.layerAPrivateRaw == null) {
                    respondError(exchange, 400, "invalidRequest")
                    return
                }
                val wrapped = exchange.requestHeaders.getFirst("X-Lacia-Key")
                contentKey = try {
                    if (wrapped.isNullOrBlank()) throw IllegalArgumentException("missing X-Lacia-Key")
                    LayerCrypto.unseal(X25519Keys.privateFrom(device.layerAPrivateRaw!!), Base64.getUrlDecoder().decode(wrapped))
                } catch (sealed: Throwable) {
                    respondError(exchange, 400, "invalidRequest")
                    return
                }
                requestText = try {
                    LayerCrypto.openBody(contentKey, bodyBytes.toString(Charsets.UTF_8)).toString(Charsets.UTF_8)
                } catch (sealed: Throwable) {
                    respondError(exchange, 400, "invalidRequest")
                    return
                }
            }
            val parsed = parseDecideRequest(requestText)
            request = parsed
            val decided = resolvedEngine.decide(parsed) { engineTrace = it }
            val actions = JSONArray()
            decided.actions.forEach { actions.put(it.toJson()) }
            val response = JSONObject()
                .put("actions", actions)
                .put("policyVersion", POLICY_VERSION)
            // Omitted rather than null: org.json consumers read optString("rawReply") == ""
            // uniformly, and an explicit JSON null would surface to them as the string "null".
            decided.rawReply?.let { response.put("rawReply", it) }
            val responseBytes = response.toString().toByteArray(Charsets.UTF_8)
            // The episode record precedes the response bytes: a client that has seen the
            // decision must also have its step recorded, with no scheduling luck involved.
            val diagnosticsPlaintext = exchange.requestHeaders.getFirst("X-Lacia-Diagnostics") == "plaintext"
            log(
                parsed,
                engineTrace,
                decided,
                outcome = "ok",
                detail = null,
                errorClass = null,
                handlerStart = handlerStart,
                sealTo = device?.layerBPubRaw?.takeIf { !diagnosticsPlaintext },
            )
            // Usage metering, the billing input (§5): only for store-backed devices; the
            // seeded personal token has no user to meter. Also precedes the response.
            if (storeBacked != null) {
                meterUsage(
                    storeBacked.auth,
                    parsed,
                    engineTrace,
                    outcome = "ok",
                    requestBytesIn = requestBytesIn,
                    responseBytesOut = responseBytes.size.toLong(),
                    model = resolvedModelName,
                )
                // The step index for the episode artifacts (tenancy for purge/export).
                if (episodeLogger != null) {
                    try {
                        accounts?.indexEpisodeStep(
                            userId = storeBacked.auth.userId,
                            deviceId = storeBacked.auth.deviceId,
                            episodeId = parsed.episodeId.ifBlank { parsed.requestId },
                            requestId = parsed.requestId,
                            step = parsed.step,
                            outcome = "ok",
                        )
                    } catch (io: Throwable) {
                        System.err.println("episode indexing failed: ${io.message}")
                    }
                }
            }
            val transitBytes = if (contentKey != null) {
                LayerCrypto.sealBody(contentKey, responseBytes).toByteArray(Charsets.UTF_8)
            } else {
                responseBytes
            }
            sendBytes(exchange, 200, transitBytes)
        } catch (bad: InvalidRequest) {
            // Not logged: a shape-invalid request carries nothing trustworthy to group by,
            // and its fix belongs to the client, not to an episode history.
            respondError(exchange, 400, "invalidRequest")
        } catch (unreachable: DecideError.ModelUnreachable) {
            log(request, engineTrace, null, outcome = "modelUnreachable", detail = engineTrace?.detail, errorClass = "modelUnreachable", handlerStart = handlerStart)
            val storeBackedFail = principal as? Principal.Device
            meterOnFailure(storeBackedFail?.auth, request, engineTrace, requestBytesIn, resolvedModelName, errorClass = "modelUnreachable")
            respondError(exchange, 502, "modelUnreachable")
        } catch (modelError: DecideError.ModelError) {
            // The record precedes the response bytes, exactly like the success path.
            log(request, engineTrace, null, outcome = "modelError", detail = engineTrace?.detail, errorClass = "modelError", handlerStart = handlerStart)
            val storeBackedFail = principal as? Principal.Device
            meterOnFailure(storeBackedFail?.auth, request, engineTrace, requestBytesIn, resolvedModelName, errorClass = "modelError")
            val body = JSONObject()
                .put("error", JSONObject().put("class", "modelError").put("hadImage", modelError.hadImage))
            respond(exchange, 502, body)
        } catch (throwable: Throwable) {
            // A bug, not a model condition: say so rather than reclassifying into an
            // error class that would make the client retry or distrust its key.
            log(request, engineTrace, null, outcome = "serverError", detail = throwable.message?.take(200), errorClass = "serverError", handlerStart = handlerStart)
            val storeBackedFail = principal as? Principal.Device
            meterOnFailure(storeBackedFail?.auth, request, engineTrace, requestBytesIn, resolvedModelName, errorClass = "serverError")
            respondError(exchange, 500, "serverError")
            throwable.printStackTrace()
        } finally {
            exchange.close()
        }
    }

    private fun log(
        request: DecideRequest?,
        trace: EngineTrace?,
        decided: Decided?,
        outcome: String,
        detail: String?,
        errorClass: String?,
        handlerStart: Long,
        sealTo: ByteArray? = null,
    ) {
        val logger = episodeLogger ?: return
        val parsed = request ?: return
        try {
            val record = EpisodeStepRecord.build(
                request = parsed,
                trace = trace,
                decided = decided,
                outcome = outcome,
                detail = detail,
                totalMs = (System.nanoTime() - handlerStart) / 1_000_000,
                modelDescription = modelDescription,
                errorClass = errorClass,
            )
            logger.writeEpisodeStep(episodeId = parsed.episodeId, requestId = parsed.requestId, step = parsed.step, record = record, sealTo = sealTo)
        } catch (io: Throwable) {
            // Logging must never fail a decide call; the step already answered the user.
            System.err.println("episode logging failed: ${io.message}")
        }
    }

    private fun meterOnFailure(
        auth: DeviceAuth?,
        request: DecideRequest?,
        engineTrace: EngineTrace?,
        requestBytesIn: Long,
        model: String?, errorClass: String,
    ) {
        if (auth != null && request != null) {
            meterUsage(auth, request, engineTrace, outcome = errorClass, requestBytesIn = requestBytesIn, responseBytesOut = 0, model = model)
        }
    }

    /** Never fails the decide call — metering is bookkeeping, not serving. */
    private fun meterUsage(
        auth: DeviceAuth,
        request: DecideRequest,
        engineTrace: EngineTrace?,
        outcome: String,
        requestBytesIn: Long,
        responseBytesOut: Long,
        model: String?,
    ) {
        try {
            accounts?.recordUsage(
                userId = auth.userId,
                deviceId = auth.deviceId,
                episodeId = request.episodeId.ifBlank { request.requestId },
                requestId = request.requestId,
                outcome = outcome,
                model = model ?: "",
                promptTokens = engineTrace?.promptTokens,
                completionTokens = engineTrace?.completionTokens,
                bytesIn = requestBytesIn,
                bytesOut = responseBytesOut,
            )
        } catch (io: Throwable) {
            System.err.println("usage metering failed: ${io.message}")
        }
    }

    /**
     * The gateway (`contract/gateway/v1`): a raw completion relay so a client that
     * already shapes its own prompts — the phone agent, whose loop builds them — can
     * route model calls through the server without changing its wire shape. Resolution
     * matches the decide path: the user's vault credential when one is readable, else
     * the server default. Metering and the gateway log record every call; the app-side
     * loop's retry semantics stay on the loop, the gateway makes one model attempt per
     * request and surfaces the same error classes.
     */
    private fun handleGateway(exchange: HttpExchange) {
        val handlerStart = System.nanoTime()
        var requestBytesIn = 0L
        var requestId = ""
        try {
            if (exchange.requestMethod != "POST") {
                respondError(exchange, 405, "invalidRequest")
                return
            }
            val header = exchange.requestHeaders.getFirst("Authorization") ?: ""
            val bearer = if (header.startsWith("Bearer ")) header.removePrefix("Bearer ").trim() else ""
            val principal = authenticate(bearer, scope = "agent:decide")
            if (principal == null) {
                respondError(exchange, 401, "auth")
                return
            }
            val device = (principal as? Principal.Device)?.auth
            val bodyBytes = Guard.readBodyCapped(exchange) ?: run {
                respondError(exchange, 413, "invalidRequest")
                return
            }
            requestBytesIn = bodyBytes.size.toLong()
            var contentKey: ByteArray? = null
            var requestText = bodyBytes.toString(Charsets.UTF_8)
            if (exchange.requestHeaders.getFirst("X-Lacia-Envelope") == "v1") {
                if (device?.layerAPrivateRaw == null) {
                    respondError(exchange, 400, "invalidRequest")
                    return
                }
                val wrapped = exchange.requestHeaders.getFirst("X-Lacia-Key")
                contentKey = try {
                    if (wrapped.isNullOrBlank()) throw IllegalArgumentException("missing X-Lacia-Key")
                    LayerCrypto.unseal(X25519Keys.privateFrom(device.layerAPrivateRaw!!), Base64.getUrlDecoder().decode(wrapped))
                } catch (sealed: Throwable) {
                    respondError(exchange, 400, "invalidRequest")
                    return
                }
                requestText = LayerCrypto.openBody(contentKey, requestText).toString(Charsets.UTF_8)
            }
            val request = runCatching { JSONObject(requestText) }.getOrNull()
            if (request == null) {
                respondError(exchange, 400, "invalidRequest")
                return
            }
            requestId = request.optString("requestId").ifBlank {
                exchange.requestHeaders.getFirst("X-Lacia-Request-Id").orEmpty().ifBlank { java.util.UUID.randomUUID().toString() }
            }
            val system = request.optString("system")
            val prompt = request.optString("prompt")
            val imageBase64 = request.optString("imageBase64").ifBlank { null }
            val tools = request.optJSONArray("tools")
            val temperature = request.optDouble("temperature", Double.NaN).takeUnless { it.isNaN() }
            val think = if (request.has("think")) request.optBoolean("think") else null
            val messagesJson = request.optJSONArray("messages")
            val messages = ArrayList<ModelMessage>()
            if (messagesJson != null) {
                if (messagesJson.length() > 64) {
                    respondError(exchange, 400, "invalidRequest")
                    return
                }
                for (index in 0 until messagesJson.length()) {
                    val turn = messagesJson.optJSONObject(index) ?: run {
                        respondError(exchange, 400, "invalidRequest")
                        return
                    }
                    val role = turn.optString("role")
                    val content = turn.optString("content")
                    if (role !in setOf("system", "user", "assistant") || content.isEmpty()) {
                        respondError(exchange, 400, "invalidRequest")
                        return
                    }
                    messages += ModelMessage(
                        role = role,
                        content = content,
                        imageBase64 = turn.optString("imageBase64").ifBlank { null },
                    )
                }
            }
            val modelConfig = device?.let { vault?.load(it.userId) ?: vault?.loadServerDefault() } ?: defaultModelConfig
            if (modelConfig == null || modelConfig.baseUrl.isBlank() || modelConfig.model.isBlank()) {
                respondError(exchange, 503, "modelConfigMissing")
                return
            }
            val started = System.nanoTime()
            val reply: ModelReply = try {
                OpenAiCompatibleModelClient(modelConfig.baseUrl, modelConfig.apiKey, modelConfig.model)
                    .completeWithTools(
                        system = system,
                        prompt = prompt,
                        imageBase64 = imageBase64,
                        messages = messages.takeIf { it.isNotEmpty() },
                        tools = tools,
                        temperature = temperature,
                        think = think,
                    )
            } catch (http: ModelHttpError) {
                val response = JSONObject().put("error", JSONObject().put("class", "modelError").put("hadImage", imageBase64 != null))
                respond(exchange, 502, response)
                gatewayLog(requestId, "modelError", modelConfig.model, system, prompt, imageBase64, null, handlerStart, contentKey != null)
                meterGateway(device, requestId, modelConfig.model, engineTraceTokens = null, outcome = "modelError", requestBytesIn = requestBytesIn, replyBytes = 0)
                return
            } catch (transport: ModelTransportError) {
                respondError(exchange, 502, "modelUnreachable")
                gatewayLog(requestId, "modelUnreachable", modelConfig.model, system, prompt, imageBase64, null, handlerStart, contentKey != null)
                meterGateway(device, requestId, modelConfig.model, engineTraceTokens = null, outcome = "modelUnreachable", requestBytesIn = requestBytesIn, replyBytes = 0)
                return
            }
            val latencyMs = (System.nanoTime() - started) / 1_000_000
            val response = JSONObject()
                .put("content", reply.content)
                .put("promptTokens", reply.promptTokens ?: JSONObject.NULL)
                .put("completionTokens", reply.completionTokens ?: JSONObject.NULL)
                .put("latencyMs", latencyMs)
                .put("requestId", requestId)
            if (reply.toolCalls.isNotEmpty()) {
                val calls = JSONArray()
                reply.toolCalls.forEach { call ->
                    calls.put(JSONObject().put("name", call.name).put("arguments", call.arguments))
                }
                response.put("toolCalls", calls)
            }
            val responseBytes = response.toString().toByteArray(Charsets.UTF_8)
            gatewayLog(
                requestId,
                "ok",
                modelConfig.model,
                system,
                prompt,
                imageBase64,
                reply.content.ifEmpty { reply.toolCalls.joinToString(" ") { call -> "tool_calls:" + call.name } },
                handlerStart,
                contentKey != null,
            )
            meterGateway(
                device, requestId, modelConfig.model,
                engineTraceTokens = listOf(reply.promptTokens, reply.completionTokens),
                outcome = "ok", requestBytesIn = requestBytesIn, replyBytes = responseBytes.size.toLong(),
            )
            val transitBytes = contentKey?.let { LayerCrypto.sealBody(it, responseBytes).toByteArray(Charsets.UTF_8) } ?: responseBytes
            sendBytes(exchange, 200, transitBytes)
        } catch (throwable: Throwable) {
            respondError(exchange, 500, "serverError")
            throwable.printStackTrace()
        } finally {
            exchange.close()
        }
    }
    /** The gateway's verbatim log, one call per file under episodes/gateway/. */
    private fun gatewayLog(
        requestId: String,
        outcome: String,
        model: String,
        system: String,
        prompt: String,
        imageBase64: String?,
        reply: String?,
        handlerStart: Long,
        sealed: Boolean,
    ) {
        val logger = episodeLogger ?: return
        try {
            val record = JSONObject()
                .put("schema", "lacia-server-gateway-call/1")
                .put("at", java.time.Instant.now().toString())
                .put("requestId", requestId)
                .put("outcome", outcome)
                .put("model", model)
                .put("system", system)
                .put("prompt", prompt)
                .putOpt("imageBase64", imageBase64)
                .putOpt("reply", reply)
                .put("totalMs", (System.nanoTime() - handlerStart) / 1_000_000)
                .put("sealed", sealed)
            logger.writeGatewayRecord(requestId, record)
        } catch (io: Throwable) {
            System.err.println("gateway logging failed: ${io.message}")
        }
    }

    /** Same never-fails rule as the decide path's metering. */
    private fun meterGateway(
        device: DeviceAuth?,
        requestId: String,
        model: String,
        engineTraceTokens: List<Int?>?,
        outcome: String,
        requestBytesIn: Long,
        replyBytes: Long,
    ) {
        val auth = device ?: return
        try {
            accounts?.recordUsage(
                userId = auth.userId,
                deviceId = auth.deviceId,
                episodeId = requestId,
                requestId = requestId,
                outcome = outcome,
                model = model,
                promptTokens = engineTraceTokens?.get(0),
                completionTokens = engineTraceTokens?.get(1),
                bytesIn = requestBytesIn,
                bytesOut = replyBytes,
            )
        } catch (io: Throwable) {
            System.err.println("usage metering failed: ${io.message}")
        }
    }

    /**
     * Device pairing (§5, Phase 2b): the dashboard-or-admin-issued code becomes a
     * device with its bearer. This endpoint is the accounts layer's only unauthenticated
     * surface, deliberately, and it answers only a POST.
     */
    private fun handlePair(exchange: HttpExchange) {
        try {
            val address = Guard.callerAddress(exchange)
            if (Guard.isBlocked("pair:$address")) {
                respondError(exchange, 429, "rateLimited")
                return
            }
            val store = accounts
            if (store == null) {
                respondError(exchange, 404, "pairingDisabled")
                return
            }
            if (exchange.requestMethod != "POST") {
                respondError(exchange, 405, "invalidRequest")
                return
            }
            val bodyBytes = Guard.readBodyCapped(exchange) ?: run {
                respondError(exchange, 413, "invalidRequest")
                return
            }
            val json = runCatching { JSONObject(bodyBytes.toString(Charsets.UTF_8)) }.getOrNull()
            val code = json?.optString("code")?.trim().orEmpty()
            val name = json?.optString("name")?.trim().orEmpty()
            val platform = json?.optString("platform")?.trim().orEmpty().ifBlank { "android" }
            if (code.isEmpty() || name.isEmpty()) {
                respondError(exchange, 400, "invalidRequest")
                return
            }
            val grant = try {
                store.redeemPairingCode(
                    code,
                    name,
                    platform,
                    layerBPubRaw = json?.optJSONObject("layerB")?.optString("pub")?.takeIf { it.isNotBlank() }?.let { raw ->
                        runCatching { Base64.getUrlDecoder().decode(raw) }.getOrNull()?.takeIf { it.size == 32 }
                    },
                )
            } catch (rejected: AccountsException) {
                // Ten strikes per address per window; a valid code clears nothing — the
                // limiter decays on its own schedule.
                Guard.strike("pair:$address")
                respond(exchange, 403, JSONObject().put("error", JSONObject().put("class", "pairingRejected")))
                return
            }
            respond(
                exchange,
                200,
                JSONObject()
                    .put("deviceId", grant.deviceId)
                    .put("deviceToken", grant.deviceToken)
                    .put("scopes", JSONArray(grant.scopes))
                    .put(
                        "layerA",
                        grant.layerAPublic?.let { raw ->
                            JSONObject()
                                .put("pub", Base64.getUrlEncoder().withoutPadding().encodeToString(raw))
                                .put("curve", "x25519")
                        } ?: JSONObject.NULL,
                    ),
            )
        } catch (throwable: Throwable) {
            respondError(exchange, 500, "serverError")
            throwable.printStackTrace()
        } finally {
            exchange.close()
        }
    }

    /** Own-row create-or-update with the 4xx paths the scoped wrapper cannot express. */
    private fun dashboardPersonasSave(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val session = sessionFrom(exchange)
        val user = session?.let { store.userBySession(it) } ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        val personasStore = personas
        if (personasStore == null) {
            respondError(exchange, 404, "dashboardDisabled")
            return
        }
        val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (body == null || body.optString("name").isBlank() || body.optString("prompt").isBlank()) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        val id = body.optLongOrNull("id") ?: -1L
        val savedId: Long
        try {
            savedId = if (id > 0) {
                if (!personasStore.update(user, id, body.optString("name"), body.optString("prompt"))) {
                    respondError(exchange, 404, "noSuchPersona")
                    return
                }
                id
            } else {
                personasStore.create(user, body.optString("name"), body.optString("prompt"))
            }
        } catch (state: IllegalStateException) {
            respondError(exchange, 409, "personaRejected")
            return
        }
        respond(exchange, 200, personasPayload(store, user).put("savedId", savedId))
    }

    private fun dashboardPersonasDelete(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val session = sessionFrom(exchange)
        val user = session?.let { store.userBySession(it) } ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        val personasStore = personas
        if (personasStore == null) {
            respondError(exchange, 404, "dashboardDisabled")
            return
        }
        val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val id = body?.optLongOrNull("id") ?: -1L
        if (id <= 0) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        respond(exchange, 200, personasPayload(store, user).put("deleted", personasStore.delete(user, id)))
    }

    private fun personasPayload(store: AccountsStore, user: Long): JSONObject {
        val rows = JSONArray()
        personas?.list(user)?.forEach { row ->
            rows.put(JSONObject().put("id", row.id).put("name", row.name).put("prompt", row.prompt).put("updatedAt", row.updatedAt))
        }
        return JSONObject().put("personas", rows)
    }

    /**
     * The paired phone's persona fetch: the "delivered at login" leg of the persona loop.
     * The device token decides the account; the response is the same library the dashboard
     * edits, so the phone never holds a persona the account did not publish.
     */
    private fun handlePersonas(exchange: HttpExchange) {
        if (exchange.requestMethod != "GET") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val store = accounts
        val personasStore = personas
        if (store == null || personasStore == null) {
            respondError(exchange, 404, "dashboardDisabled")
            return
        }
        val header = exchange.requestHeaders.getFirst("Authorization") ?: ""
        val bearer = if (header.startsWith("Bearer ")) header.removePrefix("Bearer ").trim() else ""
        val principal = authenticate(bearer, scope = "agent:self")
        val device = (principal as? Principal.Device)?.auth ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        respond(exchange, 200, personasPayload(store, device.userId))
    }

    /**
     * Settings sync for paired devices: one account's key/value map, readable and
     * writable by any device token carrying `agent:self`. The device owns the key
     * names; the server enforces shape, size, and tenancy. Last write wins per key.
     */
    private fun handleSettings(exchange: HttpExchange) {
        try {
            val store = accounts
            val settingsStore = settings
            if (store == null || settingsStore == null) {
                respondError(exchange, 404, "dashboardDisabled")
                return
            }
            val header = exchange.requestHeaders.getFirst("Authorization") ?: ""
            val bearer = if (header.startsWith("Bearer ")) header.removePrefix("Bearer ").trim() else ""
            val device = (authenticate(bearer, scope = "agent:self") as? Principal.Device)?.auth ?: run {
                respondError(exchange, 401, "auth")
                return
            }
            when (exchange.requestMethod) {
                "GET" -> respond(exchange, 200, settingsStore.payload(device.userId))
                "POST" -> {
                    val changes = readSettingsChanges(exchange) ?: return
                    settingsStore.merge(device.userId, changes)
                    respond(exchange, 200, settingsStore.payload(device.userId))
                }
                else -> respondError(exchange, 405, "invalidRequest")
            }
        } finally {
            exchange.close()
        }
    }

    /**
     * The fresh-install bootstrap: one request that answers everything the app needs before
     * its first frame — account summary, shared settings, persona library, and the server's
     * capability names. POST additionally seeds settings that do not exist yet, so the
     * language chosen during onboarding can become the account default without overwriting
     * a choice another device already made.
     */
    private fun handleSync(exchange: HttpExchange) {
        try {
            val store = accounts
            val settingsStore = settings
            val personasStore = personas
            if (store == null || settingsStore == null || personasStore == null) {
                respondError(exchange, 404, "dashboardDisabled")
                return
            }
            val header = exchange.requestHeaders.getFirst("Authorization") ?: ""
            val bearer = if (header.startsWith("Bearer ")) header.removePrefix("Bearer ").trim() else ""
            val device = (authenticate(bearer, scope = "agent:self") as? Principal.Device)?.auth ?: run {
                respondError(exchange, 401, "auth")
                return
            }
            when (exchange.requestMethod) {
                "GET" -> respond(exchange, 200, syncPayload(store, settingsStore, personasStore, device))
                "POST" -> {
                    val body = readJsonBody(exchange) ?: return
                    val settingsJson = body.optJSONObject("settings")
                    val hasActivePersona = body.has("activePersona")
                    val personasJson = body.optJSONArray("personas")

                    val drafts = ArrayList<PersonasStore.Draft>()
                    if (personasJson != null) {
                        if (personasJson.length() > PersonasStore.PER_SYNC_MAX) {
                            respondError(exchange, 400, "invalidRequest")
                            return
                        }
                        val names = HashSet<String>()
                        for (index in 0 until personasJson.length()) {
                            val row = personasJson.optJSONObject(index) ?: run {
                                respondError(exchange, 400, "invalidRequest")
                                return
                            }
                            val name = row.optString("name").trim()
                            val prompt = row.optString("prompt").trim()
                            if (name.isEmpty() || name.length > PersonasStore.NAME_MAX ||
                                prompt.isEmpty() ||
                                prompt.toByteArray(Charsets.UTF_8).size > PersonasStore.PROMPT_MAX_BYTES ||
                                !names.add(name)
                            ) {
                                respondError(exchange, 400, "invalidRequest")
                                return
                            }
                            drafts += PersonasStore.Draft(name, prompt)
                        }
                    }
                    if (settingsJson == null && !hasActivePersona && drafts.isEmpty()) {
                        respondError(exchange, 400, "invalidRequest")
                        return
                    }
                    val changes = settingsJson?.let { parseSettingsChanges(it) } ?: if (settingsJson == null) emptyMap() else run {
                        respondError(exchange, 400, "invalidRequest")
                        return
                    }

                    var activeToSet: String? = null
                    var clearActive = false
                    if (hasActivePersona) {
                        val raw = body.opt("activePersona")
                        when {
                            raw == null || JSONObject.NULL.equals(raw) -> clearActive = true
                            raw is String && raw.isNotBlank() && raw.length <= PersonasStore.NAME_MAX -> {
                                // Validate against the library as it will exist after the upload,
                                // so a brand-new persona and its selection can arrive together.
                                val candidate = raw.trim()
                                val names = personasStore.list(device.userId).map { it.name }.toMutableSet()
                                names.addAll(drafts.map { it.name })
                                if (candidate !in names) {
                                    respondError(exchange, 400, "unknownPersona")
                                    return
                                }
                                activeToSet = candidate
                            }
                            else -> {
                                respondError(exchange, 400, "invalidRequest")
                                return
                            }
                        }
                    }

                    // All validation is done; apply. Upserting personas first means the
                    // selection can name something this same call created.
                    if (drafts.isNotEmpty()) personasStore.upsertAll(device.userId, drafts)
                    settingsStore.seed(device.userId, changes)
                    if (clearActive) personasStore.setActive(device.userId, null)
                    if (activeToSet != null) personasStore.setActive(device.userId, activeToSet)
                    respond(exchange, 200, syncPayload(store, settingsStore, personasStore, device))
                }
                else -> respondError(exchange, 405, "invalidRequest")
            }
        } finally {
            exchange.close()
        }
    }

    private fun syncPayload(
        store: AccountsStore,
        settingsStore: SettingsStore,
        personasStore: PersonasStore,
        device: DeviceAuth,
    ): JSONObject {
        val access = store.decideAccess(device.userId)
        val settings = settingsStore.payload(device.userId)
        val library = personasStore.list(device.userId)
        val activeName = personasStore.active(device.userId)
            ?.takeIf { name -> library.any { it.name == name } }
        val personas = JSONArray()
        library.forEach { row ->
            personas.put(
                JSONObject()
                    .put("id", row.id)
                    .put("name", row.name)
                    .put("prompt", row.prompt)
                    .put("updatedAt", row.updatedAt),
            )
        }
        return JSONObject()
            .put(
                "account",
                JSONObject()
                    .put("email", store.emailById(device.userId) ?: "")
                    .put("role", store.roleOf(device.userId))
                    .put("tier", access.tier)
                    .put("status", access.planStatus)
                    .put("dailyQuota", access.dailyQuota)
                    .put("usedToday", access.usedToday),
            )
            .put("device", JSONObject().put("id", device.deviceId).put("scopes", JSONArray(device.scopes)))
            .put("settings", settings.getJSONObject("settings"))
            .put("settingsUpdatedAt", settings.get("updatedAt"))
            .put("activePersona", activeName ?: JSONObject.NULL)
            .put("personas", personas)
            .put(
                "server",
                JSONObject()
                    .put("policyVersion", POLICY_VERSION)
                    .put("decide", "v1")
                    .put("decidePath", "/v1/agent/decide")
                    .put("gatewayPath", "/v1/gateway/completions"),
            )
    }

    /**
     * Reads and validates the settings object of a POST body. Responds on failure (413 when
     * the body cap was hit, 400 for shape) and returns null, so callers only have to return.
     */
    private fun readJsonBody(exchange: HttpExchange): JSONObject? {
        val bytes = Guard.readBodyCapped(exchange, SettingsRules.MAX_BODY_BYTES) ?: run {
            respondError(exchange, 413, "invalidRequest")
            return null
        }
        return runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull() ?: run {
            respondError(exchange, 400, "invalidRequest")
            return null
        }
    }

    private fun parseSettingsChanges(changesJson: JSONObject): Map<String, String?>? {
        if (changesJson.length() > SettingsRules.MAX_KEYS_PER_REQUEST) return null
        val changes = LinkedHashMap<String, String?>()
        val keys = changesJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!SettingsRules.keyValid(key)) return null
            val raw = changesJson.opt(key)
            if (raw == null || JSONObject.NULL.equals(raw)) {
                changes[key] = null
                continue
            }
            val encoded = SettingsRules.encode(raw) ?: return null
            if (encoded.toByteArray(Charsets.UTF_8).size > SettingsRules.MAX_VALUE_BYTES) return null
            changes[key] = encoded
        }
        return changes
    }

    private fun readSettingsChanges(exchange: HttpExchange): Map<String, String?>? {
        val body = readJsonBody(exchange) ?: return null
        val changesJson = body.optJSONObject("settings") ?: run {
            respondError(exchange, 400, "invalidRequest")
            return null
        }
        return parseSettingsChanges(changesJson) ?: run {
            respondError(exchange, 400, "invalidRequest")
            return null
        }
    }

    /**
     * The admin surface: a session whose user carries the `admin` role. Role is read
     * per request from the store — a revoked admin loses powers on their next click.
     */
    private fun dashboardAdmin(
        exchange: HttpExchange,
        store: AccountsStore,
        method: String = "GET",
        withBody: Boolean = false,
        answer: (user: Long, body: JSONObject?) -> JSONObject,
    ) {
        if (exchange.requestMethod != method) {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val session = sessionFrom(exchange)
        val user = session?.let { store.userBySession(it) } ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        if (store.roleOf(user) != "admin") {
            respondError(exchange, 403, "forbidden")
            return
        }
        val body: JSONObject? = if (withBody) {
            runCatching { JSONObject(Guard.readBodyText(exchange) ?: "{}") }.getOrNull()
        } else {
            null
        }
        respond(exchange, 200, answer(user, body))
    }

    /**
     * The dashboard's JSON API (Phase 2c, v0): cookie-session login against the same
     * users the admin CLI manages, devices, pairing codes, usage. Every /me-scoped
     * request derives its user from the session cookie, never from body data.
     */
    private fun handleDashboard(exchange: HttpExchange) {
        try {
            val store = accounts
            if (store == null) {
                respondError(exchange, 404, "dashboardDisabled")
                return
            }
            when (exchange.requestURI.path.removePrefix("/v1/dashboard")) {
                "/signup-info" -> {
                    if (exchange.requestMethod != "GET") {
                        respondError(exchange, 405, "invalidRequest")
                        return
                    }
                    val tiers = JSONArray()
                    store.tiers().forEach { tiers.put(it.name) }
                    respond(
                        exchange,
                        200,
                        JSONObject()
                            .put("open", store.signupOpen(signupsOpen))
                            .put("emailVerification", emailer != null)
                            .put("defaultTier", store.defaultTier())
                            .put("tiers", tiers),
                    )
                }
                "/login" -> dashboardLogin(exchange, store)
                "/logout" -> dashboardLogout(exchange, store)
                "/signup" -> dashboardSignup(exchange, store)
                "/confirm-email" -> dashboardConfirmEmail(exchange, store)
                "/confirm-email-change" -> dashboardConfirmEmailChange(exchange, store)
                "/resend-confirmation" -> dashboardResendConfirmation(exchange, store)
                "/change-email" -> dashboardChangeEmail(exchange, store)
                "/delete-account" -> dashboardDeleteAccount(exchange, store)
                "/me" -> dashboardScoped(exchange, store) { _, user, _ ->
                    val access = store.decideAccess(user)
                    JSONObject()
                        .put("email", store.emailById(user) ?: "")
                        .put("role", store.roleOf(user))
                        .put(
                            "subscription",
                            JSONObject()
                                .put("tier", access.tier)
                                .put("status", access.planStatus)
                                .put("usedToday", access.usedToday)
                                .put("dailyQuota", access.dailyQuota),
                        )
                }
                "/devices" -> dashboardScoped(exchange, store) { _, user, _ ->
                    JSONObject().put("devices", JSONArray(store.devicesOf(user)))
                }
                "/pair-code" -> dashboardScoped(exchange, store, method = "POST") { _, user, _ ->
                    JSONObject().put("code", store.issuePairingCodeForUser(user)).put("expiresMinutes", 10)
                }
                "/revoke-device" -> dashboardScoped(exchange, store, method = "POST", withBody = true) { _, user, body ->
                    val deviceId = body?.optLongOrNull("deviceId") ?: -1L
                    JSONObject().put("revoked", store.revokeDevice(user, deviceId))
                }
                "/personas" -> dashboardScoped(exchange, store) { _, user, _ ->
                    personasPayload(store, user)
                }
                "/personas/save" -> dashboardPersonasSave(exchange, store)
                "/personas/delete" -> dashboardPersonasDelete(exchange, store)
                "/model" -> dashboardScoped(exchange, store) { _, user, _ ->
                    val vaultSettings = vault?.summary(user)
                    val answer = JSONObject().put("source", if (vaultSettings != null) "personal" else "server-default")
                    if (vaultSettings != null) {
                        answer.put("baseUrl", vaultSettings.getString("baseUrl"))
                            .put("model", vaultSettings.getString("model"))
                            .put("hasApiKey", vaultSettings.getBoolean("hasApiKey"))
                    }
                    answer
                }
                "/model/save" -> {
                    if (exchange.requestMethod != "POST") {
                        respondError(exchange, 405, "invalidRequest")
                        return
                    }
                    val session = sessionFrom(exchange)
                    val userId = session?.let { store.userBySession(it) } ?: run {
                        respondError(exchange, 401, "auth")
                        return
                    }
                    val settingsVault = vault ?: run {
                        respondError(exchange, 404, "dashboardDisabled")
                        return
                    }
                    val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val baseUrl = body?.optString("baseUrl")?.trim().orEmpty()
                    val model = body?.optString("model")?.trim().orEmpty()
                    if (body == null || baseUrl.isEmpty() || model.isEmpty()) {
                        respondError(exchange, 400, "invalidRequest")
                        return
                    }
                    // An empty apiKey field means "keep the stored key".
                    val apiKey = body.optString("apiKey").ifBlank { settingsVault.load(userId)?.apiKey.orEmpty() }
                    settingsVault.save(userId, ModelConfig(baseUrl = baseUrl, model = model, apiKey = apiKey))
                    respond(exchange, 200, JSONObject().put("saved", true))
                }
                "/model/test" -> dashboardModelTest(exchange, store)
                "/model/delete" -> dashboardScoped(exchange, store, method = "POST") { _, user, _ ->
                    JSONObject().put("deleted", vault?.delete(user) ?: false)
                }
                "/admin/users" -> dashboardAdmin(exchange, store) { user, _ ->
                    JSONObject()
                        .put("tiers", JSONArray(store.tiers().map { it.name }))
                        .put("defaultTier", store.defaultTier())
                        .put("signupOpen", store.signupOpen(signupsOpen))
                        .put("users", JSONArray(store.adminUserRows(store.todayUtc)))
                }
                "/admin/server" -> dashboardAdmin(exchange, store) { _, _ -> adminServerPayload(store) }
                "/admin/server/model" -> adminServerModelSave(exchange, store)
                "/admin/server/model/test" -> adminServerModelTest(exchange, store)
                "/admin/server/model/delete" -> adminServerModelDelete(exchange, store)
                "/admin/tiers" -> adminTiersSave(exchange, store)
                "/admin/set-tier" -> dashboardAdmin(exchange, store, method = "POST", withBody = true) { _, body ->
                    val target = store.idByEmail(body?.optString("email")?.trim().orEmpty())
                    val tier = body?.optString("tier")?.trim().orEmpty()
                    val ok = target != null && tier.isNotEmpty() && store.setTier(target, tier)
                    JSONObject().put("updated", ok)
                }
                "/admin/set-status" -> dashboardAdmin(exchange, store, method = "POST", withBody = true) { _, body ->
                    val target = store.idByEmail(body?.optString("email")?.trim().orEmpty())
                    val status = body?.optString("status")?.trim().orEmpty()
                    val ok = target != null && store.setSubscriptionStatus(target, status)
                    JSONObject().put("updated", ok)
                }
                "/admin/set-role" -> dashboardAdmin(exchange, store, method = "POST", withBody = true) { user, body ->
                    val target = store.idByEmail(body?.optString("email")?.trim().orEmpty())
                    val role = body?.optString("role")?.trim().orEmpty()
                    val ok = target != null && role.isNotEmpty() && store.setRole(target, role)
                    JSONObject().put("updated", ok)
                }
                "/admin/signup-switch" -> dashboardAdmin(exchange, store, method = "POST", withBody = true) { _, body ->
                    val open = body?.optBoolean("open") ?: false
                    store.setSignupOpen(open)
                    JSONObject().put("open", store.signupOpen(signupsOpen))
                }
                "/episodes" -> dashboardScoped(exchange, store) { _, user, _ ->
                    JSONObject().put("episodes", JSONArray(store.episodesOfUser(user)))
                }
                "/episodes/purge" -> {
                    if (exchange.requestMethod != "POST") {
                        respondError(exchange, 405, "invalidRequest")
                        return
                    }
                    val session = sessionFrom(exchange)
                    val userId = session?.let { store.userBySession(it) } ?: run {
                        respondError(exchange, 401, "auth")
                        return
                    }
                    val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val episodeId = body?.optString("episodeId")?.trim().orEmpty()
                    if (episodeId.isEmpty()) {
                        respondError(exchange, 400, "invalidRequest")
                        return
                    }
                    if (!store.userOwnsEpisode(userId, episodeId)) {
                        respondError(exchange, 404, "invalidRequest")
                        return
                    }
                    store.dropEpisodeIndex(episodeId)
                    respond(exchange, 200, JSONObject().put("purged", episodeLogger?.deleteEpisode(episodeId) ?: false))
                }
                "/episodes/export" -> {
                    // The one dashboard response that is not JSON: the episode's artifact
                    // files as a zip, after a tenancy check against the step index.
                    if (exchange.requestMethod != "GET") {
                        respondError(exchange, 405, "invalidRequest")
                        return@handleDashboard
                    }
                    val session = sessionFrom(exchange)
                    val userId = session?.let { store.userBySession(it) } ?: run {
                        respondError(exchange, 401, "auth")
                        return@handleDashboard
                    }
                    val query = exchange.requestURI.rawQuery?.let { raw ->
                        raw.split('&').filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') }
                    } ?: emptyMap()
                    val episodeId = query["episodeId"]?.trim().orEmpty()
                    if (episodeId.isEmpty() || !store.userOwnsEpisode(userId, episodeId)) {
                        respondError(exchange, 404, "invalidRequest")
                        return@handleDashboard
                    }
                    val zip = episodeLogger?.zipEpisode(episodeId)
                    if (zip == null) {
                        respondError(exchange, 404, "invalidRequest")
                        return@handleDashboard
                    }
                    exchange.responseHeaders.set("Content-Type", "application/zip")
                    exchange.responseHeaders.set("Content-Disposition", "attachment; filename=\"episode.zip\"")
                    exchange.sendResponseHeaders(200, zip.size.toLong())
                    exchange.responseBody.use { it.write(zip) }
                }
                "/usage" -> dashboardScoped(exchange, store) { query, user, _ ->
                    val days = query["days"]?.toIntOrNull()?.coerceIn(1, 90) ?: 7
                    val rows = JSONArray()
                    store.usageSummary(user, days).forEach { line -> rows.put(line) }
                    JSONObject().put("days", rows)
                }
                else -> respondError(exchange, 404, "invalidRequest")
            }
        } catch (rejected: AccountsException) {
            respond(exchange, 403, JSONObject().put("error", JSONObject().put("class", "pairingRejected")))
        } catch (throwable: Throwable) {
            respondError(exchange, 500, "serverError")
            throwable.printStackTrace()
        } finally {
            exchange.close()
        }
    }

    private fun dashboardLogin(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val address = Guard.callerAddress(exchange)
        if (Guard.isBlocked("login:$address")) {
            respondError(exchange, 429, "rateLimited")
            return
        }
        val bodyBytes = Guard.readBodyCapped(exchange) ?: run {
            respondError(exchange, 413, "invalidRequest")
            return
        }
        val body = runCatching { JSONObject(bodyBytes.toString(Charsets.UTF_8)) }.getOrNull()
        val email = body?.optString("email")?.trim().orEmpty()
        val password = body?.optString("password") ?: ""
        if (email.isEmpty() || password.isEmpty()) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        val verified = store.verifyUserPassword(email, password)
        if (!verified) {
            // Same answer for "no such user" and "wrong password": no oracle for either.
            // Ten failures per address per window, plus a small constant delay — a
            // wrong guess is cheap to make slower, and the delay is why it works with
            // the Argon2id verification cost rather than instead of it.
            Thread.sleep(400)
            Guard.strike("login:$address")
            respondError(exchange, 401, "auth")
            return
        }
        val userId = store.idByEmail(email) ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        if (!store.isEmailVerified(userId)) {
            respondError(exchange, 403, "emailUnverified")
            return
        }
        val session = store.createSession(userId)
        setSessionCookie(exchange, session)
        Guard.reset("login:$address")
        respond(exchange, 200, JSONObject().put("email", email.trim().lowercase()))
    }

    /**
     * "Test these values" for the Language-models panel (the counterpart of the app's
     * settings screen): one real, tiny completion through the provided settings. No
     * vault write — a failing test saves nothing.
     */
    private fun dashboardModelTest(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val session = sessionFrom(exchange)
        store.userBySession(session.orEmpty()) ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        val settingsVault = vault ?: run {
            respondError(exchange, 404, "dashboardDisabled")
            null
        }
        val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val baseUrl = body?.optString("baseUrl")?.trim().orEmpty()
        val model = body?.optString("model")?.trim().orEmpty()
        val apiKey = body?.optString("apiKey").orEmpty()
        if (settingsVault == null || baseUrl.isEmpty() || model.isEmpty()) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        val started = System.nanoTime()
        try {
            OpenAiCompatibleModelClient(baseUrl = baseUrl, apiKey = apiKey, model = model)
                .complete(
                    system = "You are a connection test. Reply with exactly: OK",
                    prompt = "Reply with exactly: OK",
                    imageBase64 = null,
                )
            respond(exchange, 200, JSONObject().put("ok", true).put("latencyMs", (System.nanoTime() - started) / 1_000_000))
        } catch (http: ModelHttpError) {
            respond(exchange, 502, JSONObject().put("ok", false).put("error", JSONObject().put("class", "modelError")))
        } catch (transport: ModelTransportError) {
            respond(exchange, 502, JSONObject().put("ok", false).put("error", JSONObject().put("class", "modelUnreachable")))
        }
    }

    /** Session + role check for the admin routes that answer with real status codes. */
    private fun adminId(exchange: HttpExchange, store: AccountsStore): Long? {
        val session = sessionFrom(exchange)
        val user = session?.let { store.userBySession(it) } ?: run {
            respondError(exchange, 401, "auth")
            return null
        }
        if (store.roleOf(user) != "admin") {
            respondError(exchange, 403, "forbidden")
            return null
        }
        return user
    }

    /**
     * The admin console's Server tab: what is configurable live (server default model,
     * tiers) and what is environment-only and therefore read-only there. The environment
     * block is deliberately display-only — port, bind, database, and the master key
     * belong to the deployment, not to a web session.
     */
    private fun adminServerPayload(store: AccountsStore): JSONObject {
        val stored = vault?.serverDefaultSummary()
        val envConfig = defaultModelConfig?.takeIf { it.baseUrl.isNotBlank() && it.model.isNotBlank() }
        val effective = stored ?: envConfig?.let {
            JSONObject()
                .put("baseUrl", it.baseUrl)
                .put("model", it.model)
                .put("hasApiKey", it.apiKey.isNotBlank())
                .put("source", "environment")
        } ?: JSONObject.NULL
        val environment = JSONObject()
            .put("port", port)
            .put("bind", bindAddress)
            .put(
                "database",
                when {
                    !System.getenv("LACIA_DB_URL").isNullOrBlank() -> "postgres"
                    !System.getenv("LACIA_DB_PATH").isNullOrBlank() -> "sqlite"
                    else -> "none"
                },
            )
            .put("episodesDir", System.getenv("LACIA_EPISODES_DIR") ?: JSONObject.NULL)
            .put("workers", System.getenv("LACIA_WORKERS")?.toIntOrNull()?.coerceIn(2, 64) ?: 12)
            .put("trustProxy", System.getenv("LACIA_TRUST_PROXY") == "true")
            .put(
                "tokenSource",
                when {
                    !System.getenv("LACIA_SERVER_TOKEN").isNullOrBlank() -> "environment"
                    !System.getenv("LACIA_SERVER_TOKEN_FILE").isNullOrBlank() -> "token file"
                    else -> "generated for this run"
                },
            )
            .put("vaultKey", if (!System.getenv("LACIA_VAULT_KEY").isNullOrBlank()) "environment" else "key file")
            .put("signupSeed", System.getenv("LACIA_SIGNUP_OPEN") != "false")
        return JSONObject()
            .put("model", effective)
            .put("modelStored", stored != null)
            .put("environment", environment)
            .put("tiers", JSONArray(store.tiers().map { JSONObject().put("name", it.name).put("dailyQuota", it.dailyQuota) }))
            .put("defaultTier", store.defaultTier())
    }

    private fun adminServerModelSave(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        adminId(exchange, store) ?: return
        val settingsVault = vault ?: run {
            respondError(exchange, 404, "dashboardDisabled")
            return
        }
        val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: run {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        val baseUrl = body.optString("baseUrl").trim().trimEnd('/')
        val model = body.optString("model").trim()
        if (baseUrl.isEmpty() || model.isEmpty()) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        // A blank key keeps the stored one, then the deployment's own key. Providers that
        // need no key are legitimate (a local Ollama), so an empty result saves as empty.
        val apiKey = body.optString("apiKey").ifBlank {
            settingsVault.loadServerDefault()?.apiKey ?: defaultModelConfig?.apiKey.orEmpty()
        }
        settingsVault.saveServerDefault(ModelConfig(baseUrl = baseUrl, model = model, apiKey = apiKey))
        respond(exchange, 200, adminServerPayload(store))
    }

    private fun adminServerModelTest(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        adminId(exchange, store) ?: return
        val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val stored = vault?.loadServerDefault()
        val baseUrl = body?.optString("baseUrl")?.trim()?.takeIf { it.isNotEmpty() }
            ?: stored?.baseUrl
            ?: defaultModelConfig?.baseUrl.orEmpty()
        val model = body?.optString("model")?.trim()?.takeIf { it.isNotEmpty() }
            ?: stored?.model
            ?: defaultModelConfig?.model.orEmpty()
        val apiKey = body?.optString("apiKey")?.takeIf { it.isNotEmpty() }
            ?: stored?.apiKey
            ?: defaultModelConfig?.apiKey.orEmpty()
        if (baseUrl.isEmpty() || model.isEmpty()) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        val started = System.nanoTime()
        try {
            OpenAiCompatibleModelClient(baseUrl = baseUrl, apiKey = apiKey, model = model)
                .complete(
                    system = "You are a connection test. Reply with exactly: OK",
                    prompt = "Reply with exactly: OK",
                    imageBase64 = null,
                )
            respond(exchange, 200, JSONObject().put("ok", true).put("latencyMs", (System.nanoTime() - started) / 1_000_000))
        } catch (http: ModelHttpError) {
            respond(exchange, 502, JSONObject().put("ok", false).put("error", JSONObject().put("class", "modelError")))
        } catch (transport: ModelTransportError) {
            respond(exchange, 502, JSONObject().put("ok", false).put("error", JSONObject().put("class", "modelUnreachable")))
        }
    }

    private fun adminServerModelDelete(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        adminId(exchange, store) ?: return
        val deleted = vault?.deleteServerDefault() ?: false
        respond(exchange, 200, adminServerPayload(store).put("reverted", deleted))
    }

    private fun adminTiersSave(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        adminId(exchange, store) ?: return
        val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: run {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        val array = body.optJSONArray("tiers") ?: run {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        val tiers = (0 until array.length()).mapNotNull { index ->
            val entry = array.optJSONObject(index) ?: return@mapNotNull null
            val name = entry.optString("name").trim()
            if (name.isEmpty() || !entry.has("dailyQuota")) return@mapNotNull null
            Plans.Tier(name = name, dailyQuota = entry.optInt("dailyQuota", Int.MIN_VALUE))
        }
        val defaultTier = body.optString("defaultTier").trim()
        if (tiers.size != array.length() || tiers.any { it.dailyQuota == Int.MIN_VALUE }) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        try {
            store.setTierPlan(tiers, defaultTier)
        } catch (invalid: IllegalArgumentException) {
            respond(
                exchange,
                400,
                JSONObject().put(
                    "error",
                    JSONObject().put("class", "invalidRequest").put("detail", invalid.message ?: ""),
                ),
            )
            return
        }
        respond(exchange, 200, adminServerPayload(store))
    }

    private fun setSessionCookie(exchange: HttpExchange, session: String) {
        val secure = exchange.requestHeaders.getFirst("X-Forwarded-Proto") == "https" && System.getProperty("LACIA_TRUST_PROXY") == "true"
        exchange.responseHeaders.add(
            "Set-Cookie",
            "$SESSION_COOKIE=$session; HttpOnly; Path=/; Max-Age=604800; SameSite=Lax" + if (secure) "; Secure" else "",
        )
    }

    /**
     * Requests an email change for the signed-in account. Password re-entry is required:
     * a stolen session should not be enough to redirect the account's mail. Nothing
     * changes until the new inbox confirms.
     */
    private fun dashboardChangeEmail(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val sender = emailer ?: run {
            respondError(exchange, 404, "emailDisabled")
            return
        }
        val session = sessionFrom(exchange)
        val userId = session?.let { store.userBySession(it) } ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        val currentEmail = store.emailById(userId) ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        if (Guard.isBlocked("change-email:$userId")) {
            respondError(exchange, 429, "rateLimited")
            return
        }
        Guard.strike("change-email:$userId")
        val body = Guard.readBodyText(exchange, 8 * 1024)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val newEmail = body?.optString("newEmail")?.trim()?.lowercase().orEmpty()
        val password = body?.optString("password").orEmpty()
        if (newEmail.isEmpty() || password.isEmpty() ||
            !Regex("[^\\s@]+@[^\\s@]+\\.[^\\s@]+").matches(newEmail)
        ) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        if (newEmail == currentEmail) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        if (!store.verifyUserPassword(currentEmail, password)) {
            Thread.sleep(300)
            respondError(exchange, 403, "auth")
            return
        }
        if (store.idByEmail(newEmail) != null) {
            respond(exchange, 409, JSONObject().put("error", JSONObject().put("class", "emailTaken")))
            return
        }
        val hours = 24L
        val token = store.createEmailChange(userId, newEmail, ttlMinutes = hours * 60)
        val sent = sender.sendEmailChange(newEmail, token, hours)
        if (sent.isFailure) {
            System.err.println("email change send failed for $currentEmail -> $newEmail: ${sent.exceptionOrNull()?.message}")
            respondError(exchange, 502, "emailFailed")
            return
        }
        respond(exchange, 200, JSONObject().put("sent", true).put("email", newEmail))
    }

    /** Redeems the link sent to the new address; the account's login identity moves here. */
    private fun dashboardConfirmEmailChange(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val body = Guard.readBodyText(exchange, 8 * 1024)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val token = body?.optString("token")?.trim().orEmpty()
        if (token.isEmpty()) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        when (val result = store.redeemEmailChange(token)) {
            is EmailChangeResult.Changed -> respond(
                exchange,
                200,
                JSONObject().put("changed", true).put("email", result.newEmail),
            )
            EmailChangeResult.EmailTaken ->
                respond(exchange, 409, JSONObject().put("error", JSONObject().put("class", "emailTaken")))
            EmailChangeResult.Expired -> respondError(exchange, 400, "expiredToken")
            EmailChangeResult.Invalid -> respondError(exchange, 400, "invalidToken")
        }
    }

    /** Confirm from the emailed link; a successful redeem signs the account in. */
    private fun dashboardConfirmEmail(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val body = Guard.readBodyText(exchange, 8 * 1024)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val token = body?.optString("token")?.trim().orEmpty()
        if (token.isEmpty()) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        when (val result = store.redeemEmailVerification(token)) {
            is EmailVerificationResult.Verified -> {
                val session = store.createSession(result.userId)
                setSessionCookie(exchange, session)
                respond(
                    exchange,
                    200,
                    JSONObject().put("verified", true).put("email", store.emailById(result.userId) ?: ""),
                )
            }
            EmailVerificationResult.Expired -> respondError(exchange, 400, "expiredToken")
            EmailVerificationResult.Invalid -> respondError(exchange, 400, "invalidToken")
        }
    }

    /**
     * Re-sends the confirmation link. The answer is the same whether the address exists,
     * is already verified, or is unknown; the caller learns nothing about accounts.
     */
    private fun dashboardResendConfirmation(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val sender = emailer ?: run {
            respondError(exchange, 404, "emailDisabled")
            return
        }
        val address = Guard.callerAddress(exchange)
        if (Guard.isBlocked("resend:$address")) {
            respondError(exchange, 429, "rateLimited")
            return
        }
        Guard.strike("resend:$address")
        val body = Guard.readBodyText(exchange, 8 * 1024)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val email = body?.optString("email")?.trim()?.lowercase().orEmpty()
        if (email.isNotEmpty()) {
            val userId = store.idByEmail(email)
            if (userId != null && !store.isEmailVerified(userId)) {
                val hours = 24L
                val token = store.createEmailVerification(userId, ttlMinutes = hours * 60)
                sender.sendConfirmation(email, token, hours).onFailure {
                    System.err.println("resend confirmation failed for $email: ${it.message}")
                }
            }
        }
        respond(exchange, 200, JSONObject().put("sent", true))
    }

    private fun dashboardSignup(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        // The admin console's switch is a stored knob (server_knobs.signup_open); gating on the
        // startup env here made the panel toggle a lie — signup-info reported open while this
        // endpoint kept refusing. The knob is the single source of truth, env its default.
        if (!store.signupOpen(signupsOpen)) {
            respondError(exchange, 403, "signupClosed")
            return
        }
        val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val email = body?.optString("email")?.trim().orEmpty()
        val password = body?.optString("password") ?: ""
        if (email.isEmpty() || password.isEmpty()) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        val normalized = email.trim().lowercase()
        val sender = emailer
        val userId = try {
            store.createUser(normalized, password, normalized, emailVerified = sender == null)
        } catch (taken: AccountsException) {
            if (taken.message?.contains("already registered", ignoreCase = true) == true) {
                respond(exchange, 403, JSONObject().put("error", JSONObject().put("class", "emailTaken")))
            } else {
                respond(exchange, 400, JSONObject().put("error", JSONObject().put("class", "invalidRequest")))
            }
            return
        }
        if (sender != null) {
            val hours = 24L
            val token = store.createEmailVerification(userId, ttlMinutes = hours * 60)
            val sent = sender.sendConfirmation(normalized, token, hours)
            if (sent.isFailure) {
                // No half-accounts: an account nobody can confirm is worse than a retry.
                runCatching { store.deleteAccount(userId) }
                System.err.println("signup email failed for $normalized: ${sent.exceptionOrNull()?.message}")
                respondError(exchange, 502, "emailFailed")
                return
            }
            respond(
                exchange,
                200,
                JSONObject().put("email", normalized).put("verificationRequired", true),
            )
            return
        }
        val session = store.createSession(userId)
        setSessionCookie(exchange, session)
        respond(exchange, 200, JSONObject().put("email", normalized))
    }

    /**
     * Account deletion (the dashboard's job 1): every owned row goes in one store
     * transaction, the session is ended, and the episode artifacts the user's device
     * tokens wrote are removed best-effort afterwards.
     */
    private fun dashboardDeleteAccount(exchange: HttpExchange, store: AccountsStore) {
        if (exchange.requestMethod != "POST") {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val session = sessionFrom(exchange)
        val userId = session?.let { store.userBySession(it) } ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        val body = Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (body?.optBoolean("confirm") != true) {
            respondError(exchange, 400, "invalidRequest")
            return
        }
        // The episode artifacts first (they need the still-alive index), then the rows.
        val episodeIds = store.episodeIdsOfUser(userId)
        val deleted = store.deleteAccount(userId)
        if (!deleted) {
            respondError(exchange, 500, "serverError")
            return
        }
        episodeIds.forEach { runCatching { episodeLogger?.deleteEpisode(it) } }
        store.endSession(session)
        exchange.responseHeaders.add("Set-Cookie", "$SESSION_COOKIE=; HttpOnly; Path=/; Max-Age=0; SameSite=Lax")
        respond(exchange, 200, JSONObject().put("deleted", true))
    }

    private fun dashboardLogout(exchange: HttpExchange, store: AccountsStore) {
        val session = sessionFrom(exchange)
        if (session != null) store.endSession(session)
        exchange.responseHeaders.add("Set-Cookie", "$SESSION_COOKIE=; HttpOnly; Path=/; Max-Age=0; SameSite=Lax")
        respond(exchange, 200, JSONObject().put("ok", true))
    }

    /**
     * Session-scoped requests: the cookie is the identity; the callback writes the
     * answer. POST paths that carry a body get it parsed (nil for empty bodies).
     */
    private fun dashboardScoped(
        exchange: HttpExchange,
        store: AccountsStore,
        method: String = "GET",
        withBody: Boolean = false,
        answer: (query: Map<String, String>, user: Long, body: JSONObject?) -> JSONObject,
    ) {
        if (exchange.requestMethod != method) {
            respondError(exchange, 405, "invalidRequest")
            return
        }
        val session = sessionFrom(exchange)
        if (session == null) {
            respondError(exchange, 401, "auth")
            return
        }
        val user = store.userBySession(session) ?: run {
            respondError(exchange, 401, "auth")
            return
        }
        val query: Map<String, String> = exchange.requestURI.rawQuery?.let { raw ->
            raw.split('&').filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=') }
        } ?: emptyMap()
        val body: JSONObject? = if (withBody) {
            Guard.readBodyText(exchange)?.let { runCatching { JSONObject(it) }.getOrNull() }
        } else {
            null
        }
        respond(exchange, 200, answer(query, user, body))
    }

    private fun sessionFrom(exchange: HttpExchange): String? {
        val cookie = exchange.requestHeaders.getFirst("Cookie") ?: return null
        return cookie.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("$SESSION_COOKIE=") }
            ?.removePrefix("$SESSION_COOKIE=")
            ?.takeIf { it.isNotBlank() }
    }

    private fun respondError(exchange: HttpExchange, status: Int, errorClass: String) {
        respond(exchange, status, JSONObject().put("error", JSONObject().put("class", errorClass)))
    }

    private fun respond(exchange: HttpExchange, status: Int, body: JSONObject): Int {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        sendBytes(exchange, status, bytes)
        return bytes.size
    }

    private fun sendBytes(exchange: HttpExchange, status: Int, bytes: ByteArray) {
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}

private fun JSONObject.optLongOrNull(name: String): Long? =
    if (has(name) && !isNull(name)) getLong(name) else null
